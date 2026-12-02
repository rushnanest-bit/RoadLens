package com.roadlens.app.data.local

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import com.roadlens.app.data.local.dao.DetectionEventDao
import com.roadlens.app.data.local.dao.HazardClusterDao
import com.roadlens.app.data.local.dao.ScanSessionDao
import com.roadlens.app.data.local.entity.DetectionEventEntity
import com.roadlens.app.data.local.entity.HazardClusterEntity
import com.roadlens.app.data.local.entity.ScanSessionEntity

/**
 * Main Room SQLite Database for offline-first RoadLens perception and session persistence.
 * Strictly under 200 lines per project engineering rules.
 */
@Database(
    entities = [
        ScanSessionEntity::class,
        DetectionEventEntity::class,
        HazardClusterEntity::class
    ],
    version = 3,
    exportSchema = false
)
abstract class RoadLensDatabase : RoomDatabase() {

    abstract fun scanSessionDao(): ScanSessionDao
    abstract fun detectionEventDao(): DetectionEventDao
    abstract fun hazardClusterDao(): HazardClusterDao

    companion object {
        @Volatile
        private var INSTANCE: RoadLensDatabase? = null

        val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE detection_events ADD COLUMN originalEvidencePath TEXT")
            }
        }

        fun getInstance(context: Context): RoadLensDatabase {
            return INSTANCE ?: synchronized(this) {
                val instance = Room.databaseBuilder(
                    context.applicationContext,
                    RoadLensDatabase::class.java,
                    "roadlens.db"
                )
                    .addMigrations(MIGRATION_2_3)
                    .build()
                INSTANCE = instance
                instance
            }
        }
    }
}
