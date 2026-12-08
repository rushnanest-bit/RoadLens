package com.roadlens.app.data.local

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.roadlens.app.data.local.dao.ScanSessionDao
import com.roadlens.app.data.repository.RoadInspectionRepository
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Instrumented Room SQLite regression tests verifying monotonic telemetry guards,
 * terminal COMPLETED status enforcement, and atomic Stop persistence transactions.
 */
@RunWith(AndroidJUnit4::class)
class ScanSessionDaoHardeningInstrumentedTest {

    private lateinit var db: RoadLensDatabase
    private lateinit var sessionDao: ScanSessionDao
    private lateinit var repo: RoadInspectionRepository

    @Before
    fun setUp() {
        val context: Context = ApplicationProvider.getApplicationContext()
        db = Room.inMemoryDatabaseBuilder(context, RoadLensDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        sessionDao = db.scanSessionDao()
        repo = RoadInspectionRepository(db)
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun newerTelemetry_isAcceptedInRoomSqlite() = runBlocking {
        val sid = repo.startSession("KA-01", "Route 1", "CAMERA", "Depot")

        assertEquals(1, sessionDao.updateSessionTelemetry(sid, distanceM = 15f, validGpsFixCount = 2, totalAnalyzedFrames = 5))
        assertEquals(1, sessionDao.updateSessionTelemetry(sid, distanceM = 15f, validGpsFixCount = 2, totalAnalyzedFrames = 6))
        assertEquals(1, sessionDao.updateSessionTelemetry(sid, distanceM = 15f, validGpsFixCount = 3, totalAnalyzedFrames = 6))
        assertEquals(1, sessionDao.updateSessionTelemetry(sid, distanceM = 42.5f, validGpsFixCount = 3, totalAnalyzedFrames = 6))

        val saved = sessionDao.getSessionById(sid)!!
        assertEquals(42.5f, saved.distanceM, 0.01f)
        assertEquals(3, saved.validGpsFixCount)
        assertEquals(6, saved.totalAnalyzedFrames)
    }

    @Test
    fun olderTelemetry_isRejectedInRoomSqlite() = runBlocking {
        val sid = repo.startSession("KA-02", "Route 2", "CAMERA", "Depot")
        assertEquals(1, sessionDao.updateSessionTelemetry(sid, distanceM = 80f, validGpsFixCount = 4, totalAnalyzedFrames = 10))

        // Older totalAnalyzedFrames, older validGpsFixCount at same frames, and smaller distance at same frames & fixes
        assertEquals(0, sessionDao.updateSessionTelemetry(sid, distanceM = 200f, validGpsFixCount = 9, totalAnalyzedFrames = 9))
        assertEquals(0, sessionDao.updateSessionTelemetry(sid, distanceM = 200f, validGpsFixCount = 3, totalAnalyzedFrames = 10))
        assertEquals(0, sessionDao.updateSessionTelemetry(sid, distanceM = 79.9f, validGpsFixCount = 4, totalAnalyzedFrames = 10))

        val saved = sessionDao.getSessionById(sid)!!
        assertEquals(80f, saved.distanceM, 0.01f)
        assertEquals(4, saved.validGpsFixCount)
        assertEquals(10, saved.totalAnalyzedFrames)
    }

    @Test
    fun telemetryAfterCompleted_isRejectedInRoomSqlite() = runBlocking {
        val sid = repo.startSession("KA-03", "Route 3", "CAMERA", "Depot")
        repo.finishSessionWithTelemetry(sid, distanceM = 120f, validGpsFixCount = 6, totalAnalyzedFrames = 12, stopLocation = "Hub")

        assertEquals(0, sessionDao.updateSessionTelemetry(sid, distanceM = 500f, validGpsFixCount = 20, totalAnalyzedFrames = 50))
        val saved = sessionDao.getSessionById(sid)!!
        assertEquals("COMPLETED", saved.status)
        assertEquals(120f, saved.distanceM, 0.01f)
        assertEquals(6, saved.validGpsFixCount)
        assertEquals(12, saved.totalAnalyzedFrames)
    }

    @Test
    fun statusChangesAfterCompleted_areRejectedInRoomSqlite() = runBlocking {
        val sid = repo.startSession("KA-04", "Route 4", "CAMERA", "Depot")
        repo.finishSessionWithTelemetry(sid, distanceM = 60f, validGpsFixCount = 3, totalAnalyzedFrames = 8, stopLocation = "Terminal")

        assertEquals(0, sessionDao.updateSessionStatus(sid, "ACTIVE"))
        assertEquals(0, sessionDao.updateSessionStatus(sid, "PAUSED"))

        val saved = sessionDao.getSessionById(sid)!!
        assertEquals("COMPLETED", saved.status)
        assertEquals("Terminal", saved.stopLocation)
    }

    @Test
    fun finishSessionWithTelemetry_persistsFinalTelemetryAndCompletedTogether() = runBlocking {
        val sid = repo.startSession("KA-05", "Route 5", "CAMERA", "Start")
        assertEquals(1, sessionDao.updateSessionStatus(sid, "PAUSED"))
        assertEquals(1, sessionDao.updateSessionStatus(sid, "ACTIVE"))

        repo.finishSessionWithTelemetry(sid, distanceM = 234.5f, validGpsFixCount = 11, totalAnalyzedFrames = 25, stopLocation = "Final Yard")

        val saved = sessionDao.getSessionById(sid)!!
        assertEquals("COMPLETED", saved.status)
        assertEquals("Final Yard", saved.stopLocation)
        assertTrue((saved.endedAt ?: 0L) > 0L)
        assertEquals(234.5f, saved.distanceM, 0.01f)
        assertEquals(11, saved.validGpsFixCount)
        assertEquals(25, saved.totalAnalyzedFrames)
    }

    @Test
    fun failedFinalTelemetryTransaction_doesNotLeaveSessionFalselyCompleted() = runBlocking {
        val sid1 = repo.startSession("KA-06", "Route 6", "CAMERA", "Depot")
        assertEquals(1, sessionDao.updateSessionTelemetry(sid1, distanceM = 50f, validGpsFixCount = 2, totalAnalyzedFrames = 5))

        // Case 1: updateSessionTelemetry throws -> finishSessionWithLocation never commits COMPLETED
        val throwingTelemetryDao = object : ScanSessionDao by sessionDao {
            override suspend fun updateSessionTelemetry(sessionId: String, distanceM: Float, validGpsFixCount: Int, totalAnalyzedFrames: Int): Int =
                throw IllegalStateException("Simulated telemetry failure")
        }
        val repo1 = RoadInspectionRepository(database = db, injectedSessionDao = throwingTelemetryDao)
        var threw1 = false
        try {
            repo1.finishSessionWithTelemetry(sid1, distanceM = 120f, validGpsFixCount = 6, totalAnalyzedFrames = 12, stopLocation = "Hub")
        } catch (_: IllegalStateException) {
            threw1 = true
        }
        assertTrue(threw1)
        val afterFail1 = sessionDao.getSessionById(sid1)!!
        assertEquals("ACTIVE", afterFail1.status)
        assertNull(afterFail1.stopLocation)
        assertNull(afterFail1.endedAt)
        assertEquals(50f, afterFail1.distanceM, 0.01f)
        assertEquals(5, afterFail1.totalAnalyzedFrames)

        // Case 2: telemetry write executes in SQLite, then finishSessionWithLocation throws -> full Room rollback
        val throwingFinishDao = object : ScanSessionDao by sessionDao {
            override suspend fun finishSessionWithLocation(sessionId: String, status: String, endedAt: Long, stopLocation: String?): Int =
                throw IllegalStateException("Simulated finish failure")
        }
        val repo2 = RoadInspectionRepository(database = db, injectedSessionDao = throwingFinishDao)
        var threw2 = false
        try {
            repo2.finishSessionWithTelemetry(sid1, distanceM = 150f, validGpsFixCount = 7, totalAnalyzedFrames = 15, stopLocation = "Hub")
        } catch (_: IllegalStateException) {
            threw2 = true
        }
        assertTrue(threw2)
        val afterFail2 = sessionDao.getSessionById(sid1)!!
        assertEquals("ACTIVE", afterFail2.status)
        assertNull(afterFail2.stopLocation)
        assertNull(afterFail2.endedAt)
        assertEquals(50f, afterFail2.distanceM, 0.01f)
        assertEquals(2, afterFail2.validGpsFixCount)
        assertEquals(5, afterFail2.totalAnalyzedFrames)

        // Case 3: stale telemetry rejected (0 rows affected) -> transaction aborts, session stays ACTIVE
        var threw3 = false
        try {
            repo.finishSessionWithTelemetry(sid1, distanceM = 10f, validGpsFixCount = 1, totalAnalyzedFrames = 2, stopLocation = "Hub")
        } catch (_: IllegalStateException) {
            threw3 = true
        }
        assertTrue(threw3)
        val afterFail3 = sessionDao.getSessionById(sid1)!!
        assertEquals("ACTIVE", afterFail3.status)
        assertNull(afterFail3.stopLocation)
        assertEquals(50f, afterFail3.distanceM, 0.01f)
    }
}
