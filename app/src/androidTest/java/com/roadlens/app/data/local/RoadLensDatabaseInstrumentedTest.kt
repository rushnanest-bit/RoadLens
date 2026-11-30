package com.roadlens.app.data.local

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.roadlens.app.data.local.dao.DetectionEventDao
import com.roadlens.app.data.local.dao.HazardClusterDao
import com.roadlens.app.data.local.dao.ScanSessionDao
import com.roadlens.app.data.local.entity.DetectionEventEntity
import com.roadlens.app.data.local.entity.HazardClusterEntity
import com.roadlens.app.data.local.entity.ScanSessionEntity
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Instrumented integration tests for Room database, DAOs, and singleton double-check locking.
 */
@RunWith(AndroidJUnit4::class)
class RoadLensDatabaseInstrumentedTest {

    private lateinit var db: RoadLensDatabase
    private lateinit var sessionDao: ScanSessionDao
    private lateinit var detectionDao: DetectionEventDao
    private lateinit var hazardClusterDao: HazardClusterDao
    private lateinit var context: Context

    @Before
    fun createDb() {
        context = ApplicationProvider.getApplicationContext()
        db = Room.inMemoryDatabaseBuilder(context, RoadLensDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        sessionDao = db.scanSessionDao()
        detectionDao = db.detectionEventDao()
        hazardClusterDao = db.hazardClusterDao()
    }

    @After
    fun closeDb() {
        db.close()
    }

    @Test
    fun testDatabaseSingletonInstance() {
        val instance1 = RoadLensDatabase.getInstance(context)
        val instance2 = RoadLensDatabase.getInstance(context)
        assertNotNull(instance1)
        assertSame(instance1, instance2)
    }

    @Test
    fun testInsertAndRetrieveScanSession() = runBlocking {
        val session = ScanSessionEntity(
            sessionId = "session-101",
            vehicleLabel = "Vehicle A",
            routeLabel = "Route 1",
            startedAt = 1000L,
            endedAt = 5000L,
            status = "COMPLETED",
            distanceM = 250f,
            sourceMode = "CAMERA"
        )
        sessionDao.insertSession(session)

        val retrieved = sessionDao.getSessionById("session-101")
        assertNotNull(retrieved)
        assertEquals("CAMERA", retrieved?.sourceMode)
        assertEquals(250f, retrieved?.distanceM)

        val allSessions = sessionDao.getAllSessions().first()
        assertEquals(1, allSessions.size)
        assertEquals("session-101", allSessions[0].sessionId)
    }

    @Test
    fun testInsertDetectionEventAndSession() = runBlocking {
        val session = ScanSessionEntity(
            sessionId = "session-202",
            vehicleLabel = "Vehicle B",
            routeLabel = "Route 2",
            startedAt = 2000L,
            endedAt = 6000L,
            status = "COMPLETED",
            distanceM = 100f,
            sourceMode = "VIDEO"
        )
        sessionDao.insertSession(session)

        val event = DetectionEventEntity(
            sessionId = "session-202",
            capturedAt = 2500L,
            classId = 3,
            className = "Pothole",
            confidence = 0.91f,
            left = 10f,
            top = 10f,
            right = 100f,
            bottom = 100f,
            latitude = 37.7749,
            longitude = -122.4194
        )
        detectionDao.insertEvent(event)

        val events = detectionDao.getEventsForSession("session-202").first()
        assertEquals(1, events.size)
        assertEquals("Pothole", events[0].className)

        // Test finishSession update
        sessionDao.finishSession("session-202", "COMPLETED", 7000L)
        val updated = sessionDao.getSessionById("session-202")
        assertEquals("COMPLETED", updated?.status)
        assertEquals(7000L, updated?.endedAt)
    }

    @Test
    fun testHazardClusterDaoOperations() = runBlocking {
        val cluster = HazardClusterEntity(
            clusterId = 1L,
            centroidLat = 37.7750,
            centroidLon = -122.4195,
            damageClass = "Pothole",
            firstSeenAt = 1000L,
            lastSeenAt = 3000L,
            eventCount = 4,
            triageLevel = "HIGH"
        )
        hazardClusterDao.insertCluster(cluster)

        val clusters = hazardClusterDao.getAllClusters().first()
        assertEquals(1, clusters.size)
        assertEquals(1L, clusters[0].clusterId)
    }
}
