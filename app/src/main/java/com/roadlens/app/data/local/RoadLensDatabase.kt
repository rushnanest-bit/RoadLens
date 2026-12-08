package com.roadlens.app.data.local

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import com.roadlens.app.data.local.dao.DetectionEventDao
import com.roadlens.app.data.local.dao.ExportSnapshotDao
import com.roadlens.app.data.local.dao.HazardClusterDao
import com.roadlens.app.data.local.dao.ReviewActionDao
import com.roadlens.app.data.local.dao.ScanSessionDao
import com.roadlens.app.data.local.entity.DetectionEventEntity
import com.roadlens.app.data.local.entity.HazardClusterEntity
import com.roadlens.app.data.local.entity.ReviewActionEntity
import com.roadlens.app.data.local.entity.ScanSessionEntity

/**
 * Main Room SQLite Database for offline-first RoadLens perception and session persistence.
 * Strictly under 200 lines per project engineering rules.
 */
@Database(
    entities = [
        ScanSessionEntity::class,
        DetectionEventEntity::class,
        HazardClusterEntity::class,
        ReviewActionEntity::class
    ],
    version = 5,
    exportSchema = true
)
abstract class RoadLensDatabase : RoomDatabase() {

    abstract fun scanSessionDao(): ScanSessionDao
    abstract fun detectionEventDao(): DetectionEventDao
    abstract fun hazardClusterDao(): HazardClusterDao
    abstract fun reviewActionDao(): ReviewActionDao
    abstract fun exportSnapshotDao(): ExportSnapshotDao

    companion object {
        @Volatile
        private var INSTANCE: RoadLensDatabase? = null

        val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE detection_events ADD COLUMN originalEvidencePath TEXT")
            }
        }

        val MIGRATION_3_4 = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE detection_events ADD COLUMN finalClassId INTEGER")
                db.execSQL("ALTER TABLE detection_events ADD COLUMN reviewedAt INTEGER")
                db.execSQL("ALTER TABLE detection_events ADD COLUMN observationCount INTEGER NOT NULL DEFAULT 1")
                db.execSQL("ALTER TABLE detection_events ADD COLUMN imageWidth INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE detection_events ADD COLUMN imageHeight INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE detection_events ADD COLUMN clusterId INTEGER")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_detection_events_clusterId` ON `detection_events` (`clusterId`)")

                db.execSQL("ALTER TABLE scan_sessions ADD COLUMN operatorLabel TEXT")
                db.execSQL("ALTER TABLE scan_sessions ADD COLUMN validGpsFixCount INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE scan_sessions ADD COLUMN totalAnalyzedFrames INTEGER NOT NULL DEFAULT 0")

                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `review_actions` (" +
                        "`actionId` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                        "`eventId` INTEGER NOT NULL, " +
                        "`action` TEXT NOT NULL, " +
                        "`previousClassId` INTEGER, " +
                        "`previousClassName` TEXT, " +
                        "`newClassId` INTEGER, " +
                        "`newClassName` TEXT, " +
                        "`reviewerLabel` TEXT, " +
                        "`actionAt` INTEGER NOT NULL, " +
                        "`note` TEXT, " +
                        "FOREIGN KEY(`eventId`) REFERENCES `detection_events`(`eventId`) ON UPDATE NO ACTION ON DELETE CASCADE)"
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_review_actions_eventId` ON `review_actions` (`eventId`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_review_actions_actionAt` ON `review_actions` (`actionAt`)")
            }
        }

        val MIGRATION_4_5 = object : Migration(4, 5) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE detection_events ADD COLUMN severity TEXT")
                db.execSQL("ALTER TABLE review_actions ADD COLUMN previousSeverity TEXT")
                db.execSQL("ALTER TABLE review_actions ADD COLUMN newSeverity TEXT")
            }
        }

        fun getInstance(context: Context): RoadLensDatabase {
            return INSTANCE ?: synchronized(this) {
                val instance = Room.databaseBuilder(
                    context.applicationContext,
                    RoadLensDatabase::class.java,
                    "roadlens.db"
                )
                    .addMigrations(MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5)
                    .build()
                INSTANCE = instance
                instance
            }
        }
    }
}
