package com.roadlens.app.data.local

import android.content.Context
import androidx.room.Room
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.roadlens.app.data.local.entity.DetectionEventEntity
import com.roadlens.app.data.local.entity.ReviewActionEntity
import com.roadlens.app.data.local.entity.ScanSessionEntity
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Instrumented tests verifying Room v3 -> v4 non-destructive migration,
 * safe column defaults, ReviewActionEntity audit history, and cascade deletes.
 * Strictly under 200 lines per project engineering rules.
 */
@RunWith(AndroidJUnit4::class)
class RoadLensMigration3To4InstrumentedTest {

    private val context: Context = ApplicationProvider.getApplicationContext()

    private fun createV3DatabaseWithSampleData(dbName: String) {
        val config = SupportSQLiteOpenHelper.Configuration.builder(context)
            .name(dbName)
            .callback(object : SupportSQLiteOpenHelper.Callback(3) {
                override fun onCreate(db: SupportSQLiteDatabase) {
                    db.execSQL(
                        "CREATE TABLE IF NOT EXISTS `scan_sessions` (`sessionId` TEXT NOT NULL, `vehicleLabel` TEXT NOT NULL, `routeLabel` TEXT NOT NULL, `startedAt` INTEGER NOT NULL, `endedAt` INTEGER, `status` TEXT NOT NULL, `distanceM` REAL NOT NULL, `modelVersion` TEXT NOT NULL, `appVersion` TEXT NOT NULL, `sourceMode` TEXT NOT NULL, `startLocation` TEXT, `stopLocation` TEXT, PRIMARY KEY(`sessionId`))"
                    )
                    db.execSQL(
                        "CREATE TABLE IF NOT EXISTS `detection_events` (`eventId` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `sessionId` TEXT NOT NULL, `capturedAt` INTEGER NOT NULL, `classId` INTEGER NOT NULL, `className` TEXT NOT NULL, `confidence` REAL NOT NULL, `left` REAL NOT NULL, `top` REAL NOT NULL, `right` REAL NOT NULL, `bottom` REAL NOT NULL, `latitude` REAL, `longitude` REAL, `gpsAccuracyM` REAL, `locationSource` TEXT NOT NULL, `evidencePath` TEXT, `reviewStatus` TEXT NOT NULL, `reviewerClass` TEXT, `notes` TEXT, `originalEvidencePath` TEXT, FOREIGN KEY(`sessionId`) REFERENCES `scan_sessions`(`sessionId`) ON UPDATE NO ACTION ON DELETE CASCADE )"
                    )
                    db.execSQL("CREATE INDEX IF NOT EXISTS `index_detection_events_sessionId` ON `detection_events` (`sessionId`)")
                    db.execSQL("CREATE INDEX IF NOT EXISTS `index_detection_events_classId` ON `detection_events` (`classId`)")
                    db.execSQL("CREATE INDEX IF NOT EXISTS `index_detection_events_reviewStatus` ON `detection_events` (`reviewStatus`)")
                    db.execSQL(
                        "CREATE TABLE IF NOT EXISTS `hazard_clusters` (`clusterId` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `centroidLat` REAL NOT NULL, `centroidLon` REAL NOT NULL, `damageClass` TEXT NOT NULL, `firstSeenAt` INTEGER NOT NULL, `lastSeenAt` INTEGER NOT NULL, `eventCount` INTEGER NOT NULL, `distinctSessionCount` INTEGER NOT NULL, `triageLevel` TEXT NOT NULL)"
                    )
                    db.execSQL(
                        "INSERT INTO scan_sessions VALUES ('v3-sess', 'TRUCK-V3', 'Route-V3', 1000, 2000, 'COMPLETED', 250.0, 'yolo11n-v1.0', '1.0', 'CAMERA', 'Depot', 'Hub')"
                    )
                    db.execSQL(
                        "INSERT INTO detection_events (eventId, sessionId, capturedAt, classId, className, confidence, left, top, right, bottom, latitude, longitude, gpsAccuracyM, locationSource, evidencePath, reviewStatus, reviewerClass, notes, originalEvidencePath) VALUES (10, 'v3-sess', 1500, 3, 'Pothole (D40)', 0.92, 10.0, 20.0, 110.0, 120.0, 12.97, 77.59, 6.0, 'GPS', '/v3/ann.jpg', 'PENDING', NULL, NULL, '/v3/orig.jpg')"
                    )
                }

                override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
            })
            .build()
        FrameworkSQLiteOpenHelperFactory().create(config).writableDatabase.close()
    }

    @Test
    fun migration3To4_preservesV3RowsAppliesDefaultsAndSupportsReviewActions() = runBlocking {
        val dbName = "migration_3_4_${System.currentTimeMillis()}.db"
        context.deleteDatabase(dbName)
        createV3DatabaseWithSampleData(dbName)

        val migratedDb = Room.databaseBuilder(context, RoadLensDatabase::class.java, dbName)
            .addMigrations(RoadLensDatabase.MIGRATION_2_3, RoadLensDatabase.MIGRATION_3_4, RoadLensDatabase.MIGRATION_4_5)
            .allowMainThreadQueries()
            .build()
        try {
            val session = migratedDb.scanSessionDao().getSessionById("v3-sess")!!
            assertEquals("TRUCK-V3", session.vehicleLabel)
            assertEquals("1.0", session.appVersion)
            assertNull(session.operatorLabel)
            assertEquals(0, session.validGpsFixCount)
            assertEquals(0, session.totalAnalyzedFrames)

            val events = migratedDb.detectionEventDao().getEventsForSessionOnce("v3-sess")
            assertEquals(1, events.size)
            val event = events.single()
            assertEquals(10L, event.eventId)
            assertEquals("/v3/ann.jpg", event.evidencePath)
            assertEquals("/v3/orig.jpg", event.originalEvidencePath)
            assertNull(event.finalClassId)
            assertNull(event.reviewedAt)
            assertEquals(1, event.observationCount)
            assertEquals(0, event.imageWidth)
            assertEquals(0, event.imageHeight)
            assertNull(event.clusterId)
            assertNull(event.severity)

            val actionId = migratedDb.reviewActionDao().insertAction(
                ReviewActionEntity(
                    eventId = 10L,
                    action = "CONFIRMED",
                    previousClassId = 3,
                    previousClassName = "Pothole (D40)",
                    newClassId = 3,
                    newClassName = "Pothole (D40)",
                    reviewerLabel = "QA-1",
                    actionAt = 3000L,
                    note = "Confirmed post-migration"
                )
            )
            assertTrue(actionId > 0L)
            val actions = migratedDb.reviewActionDao().getActionsForEventOnce(10L)
            assertEquals(1, actions.size)
            assertEquals("QA-1", actions[0].reviewerLabel)
        } finally {
            migratedDb.close()
            context.deleteDatabase(dbName)
        }
    }

    @Test
    fun reviewActionDao_preservesOriginalAiPredictionAndCascadesOnEventAndSessionDelete() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, RoadLensDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        try {
            db.scanSessionDao().insertSession(
                ScanSessionEntity("s-casc", "VAN-1", "Main St", 1000L, operatorLabel = "Op-1")
            )
            val eventId1 = db.detectionEventDao().insertEvent(
                DetectionEventEntity(
                    sessionId = "s-casc", capturedAt = 1100L, classId = 3, className = "Pothole (D40)",
                    confidence = 0.89f, left = 0f, top = 0f, right = 50f, bottom = 50f, imageWidth = 640, imageHeight = 480
                )
            )
            val eventId2 = db.detectionEventDao().insertEvent(
                DetectionEventEntity(
                    sessionId = "s-casc", capturedAt = 1200L, classId = 0, className = "Longitudinal Crack (D00)",
                    confidence = 0.78f, left = 10f, top = 10f, right = 60f, bottom = 60f, imageWidth = 640, imageHeight = 480
                )
            )

            db.detectionEventDao().updateReviewDetails(eventId1, "CONFIRMED", 2, "Alligator Crack (D20)", "Relabelled", 2000L)
            val relabelled = db.detectionEventDao().getEventById(eventId1)!!
            assertEquals(3, relabelled.classId)
            assertEquals("Pothole (D40)", relabelled.className)
            assertEquals(0.89f, relabelled.confidence, 0.0001f)
            assertEquals(2, relabelled.finalClassId)
            assertEquals("Alligator Crack (D20)", relabelled.reviewerClass)
            assertEquals(2000L, relabelled.reviewedAt)

            db.reviewActionDao().insertAction(ReviewActionEntity(eventId = eventId1, action = "RELABELLED", previousClassId = 3, newClassId = 2, actionAt = 2000L))
            db.reviewActionDao().insertAction(ReviewActionEntity(eventId = eventId2, action = "DISMISSED", previousClassId = 0, newClassId = 0, actionAt = 2100L))
            assertEquals(2, db.reviewActionDao().getAllActions().first().size)

            db.detectionEventDao().deleteEventById(eventId1)
            assertTrue(db.reviewActionDao().getActionsForEventOnce(eventId1).isEmpty())
            assertEquals(1, db.reviewActionDao().getAllActions().first().size)

            db.scanSessionDao().deleteSessionById("s-casc")
            assertTrue(db.reviewActionDao().getAllActions().first().isEmpty())
        } finally {
            db.close()
        }
    }
}
