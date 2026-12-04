package com.roadlens.app.data.local

import android.content.Context
import androidx.room.Room
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.roadlens.app.data.local.entity.ReviewActionEntity
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Instrumented tests verifying Room v4 -> v5 non-destructive migration,
 * null severity defaults on existing rows, audit history preservation,
 * foreign keys/indices retention, and severity persistence.
 * Strictly under 200 lines per project engineering rules.
 */
@RunWith(AndroidJUnit4::class)
class RoadLensMigration4To5InstrumentedTest {

    private val context: Context = ApplicationProvider.getApplicationContext()

    private fun createV4DatabaseWithSampleData(dbName: String) {
        val config = SupportSQLiteOpenHelper.Configuration.builder(context)
            .name(dbName)
            .callback(object : SupportSQLiteOpenHelper.Callback(4) {
                override fun onCreate(db: SupportSQLiteDatabase) {
                    db.execSQL(
                        "CREATE TABLE IF NOT EXISTS `scan_sessions` (`sessionId` TEXT NOT NULL, `vehicleLabel` TEXT NOT NULL, `routeLabel` TEXT NOT NULL, `startedAt` INTEGER NOT NULL, `endedAt` INTEGER, `status` TEXT NOT NULL, `distanceM` REAL NOT NULL, `modelVersion` TEXT NOT NULL, `appVersion` TEXT NOT NULL, `sourceMode` TEXT NOT NULL, `startLocation` TEXT, `stopLocation` TEXT, `operatorLabel` TEXT, `validGpsFixCount` INTEGER NOT NULL DEFAULT 0, `totalAnalyzedFrames` INTEGER NOT NULL DEFAULT 0, PRIMARY KEY(`sessionId`))"
                    )
                    db.execSQL(
                        "CREATE TABLE IF NOT EXISTS `detection_events` (`eventId` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `sessionId` TEXT NOT NULL, `capturedAt` INTEGER NOT NULL, `classId` INTEGER NOT NULL, `className` TEXT NOT NULL, `confidence` REAL NOT NULL, `left` REAL NOT NULL, `top` REAL NOT NULL, `right` REAL NOT NULL, `bottom` REAL NOT NULL, `latitude` REAL, `longitude` REAL, `gpsAccuracyM` REAL, `locationSource` TEXT NOT NULL, `evidencePath` TEXT, `reviewStatus` TEXT NOT NULL, `reviewerClass` TEXT, `notes` TEXT, `originalEvidencePath` TEXT, `finalClassId` INTEGER, `reviewedAt` INTEGER, `observationCount` INTEGER NOT NULL DEFAULT 1, `imageWidth` INTEGER NOT NULL DEFAULT 0, `imageHeight` INTEGER NOT NULL DEFAULT 0, `clusterId` INTEGER, FOREIGN KEY(`sessionId`) REFERENCES `scan_sessions`(`sessionId`) ON UPDATE NO ACTION ON DELETE CASCADE )"
                    )
                    db.execSQL("CREATE INDEX IF NOT EXISTS `index_detection_events_sessionId` ON `detection_events` (`sessionId`)")
                    db.execSQL("CREATE INDEX IF NOT EXISTS `index_detection_events_classId` ON `detection_events` (`classId`)")
                    db.execSQL("CREATE INDEX IF NOT EXISTS `index_detection_events_reviewStatus` ON `detection_events` (`reviewStatus`)")
                    db.execSQL("CREATE INDEX IF NOT EXISTS `index_detection_events_clusterId` ON `detection_events` (`clusterId`)")
                    db.execSQL(
                        "CREATE TABLE IF NOT EXISTS `hazard_clusters` (`clusterId` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `centroidLat` REAL NOT NULL, `centroidLon` REAL NOT NULL, `damageClass` TEXT NOT NULL, `firstSeenAt` INTEGER NOT NULL, `lastSeenAt` INTEGER NOT NULL, `eventCount` INTEGER NOT NULL, `distinctSessionCount` INTEGER NOT NULL, `triageLevel` TEXT NOT NULL)"
                    )
                    db.execSQL(
                        "CREATE TABLE IF NOT EXISTS `review_actions` (`actionId` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `eventId` INTEGER NOT NULL, `action` TEXT NOT NULL, `previousClassId` INTEGER, `previousClassName` TEXT, `newClassId` INTEGER, `newClassName` TEXT, `reviewerLabel` TEXT, `actionAt` INTEGER NOT NULL, `note` TEXT, FOREIGN KEY(`eventId`) REFERENCES `detection_events`(`eventId`) ON UPDATE NO ACTION ON DELETE CASCADE )"
                    )
                    db.execSQL("CREATE INDEX IF NOT EXISTS `index_review_actions_eventId` ON `review_actions` (`eventId`)")
                    db.execSQL("CREATE INDEX IF NOT EXISTS `index_review_actions_actionAt` ON `review_actions` (`actionAt`)")

                    db.execSQL(
                        "INSERT INTO scan_sessions VALUES ('v4-sess', 'TRUCK-V4', 'Route-V4', 1000, 2000, 'COMPLETED', 300.0, 'yolo11n-v1.0', '1.0', 'CAMERA', 'Depot', 'Hub', 'Op-4', 5, 12)"
                    )
                    db.execSQL(
                        "INSERT INTO detection_events VALUES (20, 'v4-sess', 1500, 3, 'Pothole (D40)', 0.94, 10.0, 20.0, 110.0, 120.0, 12.97, 77.59, 4.0, 'GPS', '/v4/ann.jpg', 'CONFIRMED', 'Alligator Crack (D20)', 'Checked', '/v4/orig.jpg', 2, 1800, 1, 640, 480, NULL)"
                    )
                    db.execSQL(
                        "INSERT INTO review_actions VALUES (1, 20, 'RELABELLED', 3, 'Pothole (D40)', 2, 'Alligator Crack (D20)', 'Reviewer-A', 1800, 'Checked')"
                    )
                }

                override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
            })
            .build()
        FrameworkSQLiteOpenHelperFactory().create(config).writableDatabase.close()
    }

    @Test
    fun migration4To5_preservesEventsAndActionsDefaultsSeverityToNullAndPersistsSeverityChanges() = runBlocking {
        val dbName = "migration_4_5_${System.currentTimeMillis()}.db"
        context.deleteDatabase(dbName)
        createV4DatabaseWithSampleData(dbName)

        val migratedDb = Room.databaseBuilder(context, RoadLensDatabase::class.java, dbName)
            .addMigrations(RoadLensDatabase.MIGRATION_2_3, RoadLensDatabase.MIGRATION_3_4, RoadLensDatabase.MIGRATION_4_5)
            .allowMainThreadQueries()
            .build()
        try {
            val event = migratedDb.detectionEventDao().getEventById(20L)!!
            assertEquals(3, event.classId)
            assertEquals("Pothole (D40)", event.className)
            assertEquals(2, event.finalClassId)
            assertEquals("Alligator Crack (D20)", event.reviewerClass)
            assertEquals("CONFIRMED", event.reviewStatus)
            assertNull(event.severity)

            val existingActions = migratedDb.reviewActionDao().getActionsForEventOnce(20L)
            assertEquals(1, existingActions.size)
            assertEquals("RELABELLED", existingActions[0].action)
            assertNull(existingActions[0].previousSeverity)
            assertNull(existingActions[0].newSeverity)

            migratedDb.detectionEventDao().updateSeverity(20L, "HIGH", 2500L)
            migratedDb.reviewActionDao().insertAction(
                ReviewActionEntity(
                    eventId = 20L,
                    action = "SEVERITY_UPDATED",
                    previousClassId = 2,
                    previousClassName = "Alligator Crack (D20)",
                    newClassId = 2,
                    newClassName = "Alligator Crack (D20)",
                    reviewerLabel = "Reviewer-B",
                    actionAt = 2500L,
                    note = "Escalated to HIGH",
                    previousSeverity = null,
                    newSeverity = "HIGH"
                )
            )

            val updatedEvent = migratedDb.detectionEventDao().getEventById(20L)!!
            assertEquals("HIGH", updatedEvent.severity)
            assertEquals(2500L, updatedEvent.reviewedAt)

            val updatedActions = migratedDb.reviewActionDao().getActionsForEventOnce(20L)
            assertEquals(2, updatedActions.size)
            assertEquals("SEVERITY_UPDATED", updatedActions[0].action)
            assertNull(updatedActions[0].previousSeverity)
            assertEquals("HIGH", updatedActions[0].newSeverity)

            // Verify FK cascade delete still removes detection_events and review_actions
            migratedDb.scanSessionDao().deleteSessionById("v4-sess")
            assertNull(migratedDb.detectionEventDao().getEventById(20L))
            assertTrue(migratedDb.reviewActionDao().getAllActions().first().isEmpty())
        } finally {
            migratedDb.close()
            context.deleteDatabase(dbName)
        }
    }
}
