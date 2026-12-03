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
        val cluster = HazardClusterEntity(clusterId = 1L, centroidLat = 37.7750, centroidLon = -122.4195, damageClass = "Pothole", firstSeenAt = 1000L, lastSeenAt = 3000L, eventCount = 4, triageLevel = "HIGH")
        hazardClusterDao.insertCluster(cluster)
        val clusters = hazardClusterDao.getAllClusters().first()
        assertEquals(1, clusters.size)
        assertEquals(1L, clusters[0].clusterId)
    }

    @Test
    fun testDetectionDaoCountsAndReviewUpdates() = runBlocking {
        val session = ScanSessionEntity("session-303", "Vehicle C", "Route 3", 3000L, sourceMode = "CAMERA")
        sessionDao.insertSession(session)

        val pothole = DetectionEventEntity(sessionId = "session-303", capturedAt = 3100L, classId = 3, className = "Pothole", confidence = 0.95f, left = 10f, top = 10f, right = 50f, bottom = 50f, reviewStatus = "PENDING")
        val crack = DetectionEventEntity(sessionId = "session-303", capturedAt = 3200L, classId = 1, className = "Longitudinal Crack", confidence = 0.88f, left = 20f, top = 20f, right = 60f, bottom = 60f, reviewStatus = "PENDING")

        val id1 = detectionDao.insertEvent(pothole)
        val id2 = detectionDao.insertEvent(crack)

        assertEquals(2, detectionDao.getTotalHazardsCount().first())
        assertEquals(1, detectionDao.getPotholesCount().first())
        assertEquals(2, detectionDao.getPendingReviewCount().first())

        detectionDao.updateReviewStatus(id1, "CONFIRMED", "Pothole", "Verified")
        assertEquals(1, detectionDao.getPendingReviewCount().first())

        detectionDao.updateReviewStatus(id2, "DISMISSED", null, "False positive")
        assertEquals(0, detectionDao.getPendingReviewCount().first())
        assertEquals(1, detectionDao.getTotalHazardsCount().first())
        assertEquals(1, detectionDao.getPotholesCount().first())

        val allEvents = detectionDao.getAllEvents().first()
        assertEquals(2, allEvents.size)
        val updatedPothole = allEvents.first { it.eventId == id1 }
        assertEquals("CONFIRMED", updatedPothole.reviewStatus)
        assertEquals("Verified", updatedPothole.notes)

        detectionDao.updateReviewStatus(id1, "DISMISSED", "Pothole", "Duplicate")
        assertEquals(0, detectionDao.getTotalHazardsCount().first())
        assertEquals(0, detectionDao.getPotholesCount().first())
        assertEquals(2, detectionDao.getAllEvents().first().size)
    }

    @Test
    fun testGetPotholesCount_usesEffectiveClassificationAndExcludesDismissed() = runBlocking {
        val session = ScanSessionEntity("session-eff", "Vehicle E", "Route E", 4000L, sourceMode = "CAMERA")
        sessionDao.insertSession(session)

        val crackId = detectionDao.insertEvent(
            DetectionEventEntity(sessionId = "session-eff", capturedAt = 4100L, classId = 0, className = "Longitudinal Crack (D00)", confidence = 0.85f, left = 0f, top = 0f, right = 10f, bottom = 10f)
        )
        val potholeId = detectionDao.insertEvent(
            DetectionEventEntity(sessionId = "session-eff", capturedAt = 4200L, classId = 3, className = "Pothole (D40)", confidence = 0.90f, left = 0f, top = 0f, right = 10f, bottom = 10f)
        )
        assertEquals(1, detectionDao.getPotholesCount().first())

        // Relabel crack -> Pothole (3) => count becomes 2
        detectionDao.updateReviewDetails(crackId, "CONFIRMED", 3, "Pothole (D40)", null, 5000L)
        assertEquals(2, detectionDao.getPotholesCount().first())

        // Relabel original pothole -> Alligator Crack (2) => count becomes 1
        detectionDao.updateReviewDetails(potholeId, "CONFIRMED", 2, "Alligator Crack (D20)", null, 5100L)
        assertEquals(1, detectionDao.getPotholesCount().first())

        // Dismiss relabelled pothole => count becomes 0, while raw AI fields remain intact
        detectionDao.updateReviewDetails(crackId, "DISMISSED", 3, "Pothole (D40)", "False alarm", 5200L)
        assertEquals(0, detectionDao.getPotholesCount().first())
        val storedCrack = detectionDao.getEventById(crackId)!!
        assertEquals(0, storedCrack.classId)
        assertEquals("Longitudinal Crack (D00)", storedCrack.className)
    }

    @Test
    fun testEmptyCountsAndDaoEdgeCases() = runBlocking {
        assertEquals(0, detectionDao.getTotalHazardsCount().first())
        assertEquals(0, detectionDao.getPotholesCount().first())
        assertEquals(0, detectionDao.getPendingReviewCount().first())
        assertTrue(detectionDao.getAllEvents().first().isEmpty())
        assertNull(sessionDao.getSessionById("non-existent"))
    }

    @Test
    fun testMigration2To3_preservesExistingSessionsAndEventsWithNullOriginalPath() = runBlocking {
        val dbName = "migration_test_${System.currentTimeMillis()}.db"
        context.deleteDatabase(dbName)

        // Create a version-2 SQLite database manually with pre-existing rows
        val helperFactory = androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory()
        val config = androidx.sqlite.db.SupportSQLiteOpenHelper.Configuration.builder(context)
            .name(dbName)
            .callback(object : androidx.sqlite.db.SupportSQLiteOpenHelper.Callback(2) {
                override fun onCreate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                    db.execSQL(
                        "CREATE TABLE IF NOT EXISTS `scan_sessions` (`sessionId` TEXT NOT NULL, `vehicleLabel` TEXT NOT NULL, `routeLabel` TEXT NOT NULL, `startedAt` INTEGER NOT NULL, `endedAt` INTEGER, `status` TEXT NOT NULL, `distanceM` REAL NOT NULL, `modelVersion` TEXT NOT NULL, `appVersion` TEXT NOT NULL, `sourceMode` TEXT NOT NULL, `startLocation` TEXT, `stopLocation` TEXT, PRIMARY KEY(`sessionId`))"
                    )
                    db.execSQL(
                        "CREATE TABLE IF NOT EXISTS `detection_events` (`eventId` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `sessionId` TEXT NOT NULL, `capturedAt` INTEGER NOT NULL, `classId` INTEGER NOT NULL, `className` TEXT NOT NULL, `confidence` REAL NOT NULL, `left` REAL NOT NULL, `top` REAL NOT NULL, `right` REAL NOT NULL, `bottom` REAL NOT NULL, `latitude` REAL, `longitude` REAL, `gpsAccuracyM` REAL, `locationSource` TEXT NOT NULL, `evidencePath` TEXT, `reviewStatus` TEXT NOT NULL, `reviewerClass` TEXT, `notes` TEXT, FOREIGN KEY(`sessionId`) REFERENCES `scan_sessions`(`sessionId`) ON UPDATE NO ACTION ON DELETE CASCADE )"
                    )
                    db.execSQL("CREATE INDEX IF NOT EXISTS `index_detection_events_sessionId` ON `detection_events` (`sessionId`)")
                    db.execSQL("CREATE INDEX IF NOT EXISTS `index_detection_events_classId` ON `detection_events` (`classId`)")
                    db.execSQL("CREATE INDEX IF NOT EXISTS `index_detection_events_reviewStatus` ON `detection_events` (`reviewStatus`)")
                    db.execSQL(
                        "CREATE TABLE IF NOT EXISTS `hazard_clusters` (`clusterId` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `centroidLat` REAL NOT NULL, `centroidLon` REAL NOT NULL, `damageClass` TEXT NOT NULL, `firstSeenAt` INTEGER NOT NULL, `lastSeenAt` INTEGER NOT NULL, `eventCount` INTEGER NOT NULL, `distinctSessionCount` INTEGER NOT NULL, `triageLevel` TEXT NOT NULL)"
                    )
                    db.execSQL(
                        "INSERT INTO scan_sessions VALUES ('v2-sess', 'TRUCK-V2', 'Route-V2', 1000, 2000, 'COMPLETED', 100.0, 'yolo11n-v1.0', '1.0', 'CAMERA', 'Start', 'End')"
                    )
                    db.execSQL(
                        "INSERT INTO detection_events (eventId, sessionId, capturedAt, classId, className, confidence, left, top, right, bottom, latitude, longitude, gpsAccuracyM, locationSource, evidencePath, reviewStatus, reviewerClass, notes) VALUES (1, 'v2-sess', 1500, 3, 'Pothole (D40)', 0.9, 1.0, 2.0, 3.0, 4.0, 12.9, 77.5, 5.0, 'GPS', '/old/ann.jpg', 'PENDING', NULL, NULL)"
                    )
                }

                override fun onUpgrade(db: androidx.sqlite.db.SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
            })
            .build()
        helperFactory.create(config).writableDatabase.close()

        val migratedDb = Room.databaseBuilder(context, RoadLensDatabase::class.java, dbName)
            .addMigrations(RoadLensDatabase.MIGRATION_2_3, RoadLensDatabase.MIGRATION_3_4, RoadLensDatabase.MIGRATION_4_5)
            .allowMainThreadQueries()
            .build()
        try {
            val sessions = migratedDb.scanSessionDao().getAllSessions().first()
            val events = migratedDb.detectionEventDao().getEventsForSessionOnce("v2-sess")
            assertEquals(1, sessions.size)
            assertEquals("TRUCK-V2", sessions[0].vehicleLabel)
            assertEquals(1, events.size)
            assertEquals("/old/ann.jpg", events[0].evidencePath)
            assertNull(events[0].originalEvidencePath)
            assertNull(events[0].severity)

            // Deleting session cascades to detection_events
            migratedDb.scanSessionDao().deleteSessionById("v2-sess")
            assertTrue(migratedDb.detectionEventDao().getEventsForSessionOnce("v2-sess").isEmpty())
        } finally {
            migratedDb.close()
            context.deleteDatabase(dbName)
        }
    }
}
