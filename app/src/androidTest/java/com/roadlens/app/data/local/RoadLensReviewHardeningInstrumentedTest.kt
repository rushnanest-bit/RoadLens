package com.roadlens.app.data.local

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.roadlens.app.data.local.dao.ReviewActionDao
import com.roadlens.app.data.local.entity.DetectionEventEntity
import com.roadlens.app.data.local.entity.ReviewActionEntity
import com.roadlens.app.data.local.entity.ScanSessionEntity
import com.roadlens.app.data.repository.RoadInspectionRepository
import com.roadlens.app.domain.model.ReviewStatus
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Instrumented Room tests verifying atomic transaction rollback, concurrent review safety,
 * reactive status-filtered queries, single-event Flow updates, and effective classification counts.
 * Strictly under 200 lines per project engineering rules.
 */
@RunWith(AndroidJUnit4::class)
class RoadLensReviewHardeningInstrumentedTest {

    private lateinit var db: RoadLensDatabase
    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        db = Room.inMemoryDatabaseBuilder(context, RoadLensDatabase::class.java)
            .allowMainThreadQueries()
            .build()
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun updateReview_rollsBackEntireTransactionWhenAuditInsertFails() = runBlocking {
        db.scanSessionDao().insertSession(ScanSessionEntity("s-tx", "VAN-1", "Main", 1000L))
        val eventId = db.detectionEventDao().insertEvent(
            DetectionEventEntity(
                sessionId = "s-tx", capturedAt = 1100L, classId = 0, className = "Longitudinal Crack (D00)",
                confidence = 0.85f, left = 0f, top = 0f, right = 40f, bottom = 40f, notes = "Original note"
            )
        )
        val failingAuditDao = object : ReviewActionDao {
            override suspend fun insertAction(action: ReviewActionEntity): Long {
                throw IllegalStateException("Simulated audit insert failure")
            }
            override fun getActionsForEvent(eventId: Long): Flow<List<ReviewActionEntity>> = db.reviewActionDao().getActionsForEvent(eventId)
            override suspend fun getActionsForEventOnce(eventId: Long): List<ReviewActionEntity> = db.reviewActionDao().getActionsForEventOnce(eventId)
            override fun getAllActions(): Flow<List<ReviewActionEntity>> = db.reviewActionDao().getAllActions()
        }
        val repo = RoadInspectionRepository(database = db, injectedReviewActionDao = failingAuditDao)

        var threw = false
        try {
            repo.updateReview(
                eventId = eventId, status = "CONFIRMED", finalClassId = 3,
                severity = "CRITICAL", notes = "Should roll back", reviewedAt = 5000L
            )
        } catch (_: IllegalStateException) {
            threw = true
        }
        assertTrue(threw)

        val persisted = db.detectionEventDao().getEventById(eventId)!!
        assertEquals("PENDING", persisted.reviewStatus)
        assertNull(persisted.finalClassId)
        assertNull(persisted.reviewerClass)
        assertNull(persisted.severity)
        assertNull(persisted.reviewedAt)
        assertEquals("Original note", persisted.notes)
        assertTrue(db.reviewActionDao().getActionsForEventOnce(eventId).isEmpty())
    }

    @Test
    fun concurrentUpdateReviewCalls_serializeCleanlyAndPreserveConsistentAudit() = runBlocking {
        db.scanSessionDao().insertSession(ScanSessionEntity("s-conc", "VAN-2", "Ring", 1000L))
        val eventId = db.detectionEventDao().insertEvent(
            DetectionEventEntity(
                sessionId = "s-conc", capturedAt = 1200L, classId = 1, className = "Transverse Crack (D10)",
                confidence = 0.80f, left = 0f, top = 0f, right = 20f, bottom = 20f
            )
        )
        val repo = RoadInspectionRepository(database = db)

        listOf(
            async { repo.updateReview(eventId, status = "CONFIRMED", finalClassId = 3, reviewedAt = 2000L) },
            async { repo.updateReview(eventId, status = "CONFIRMED", severity = "HIGH", notes = "Verified", reviewedAt = 3000L) }
        ).awaitAll()

        val updated = db.detectionEventDao().getEventById(eventId)!!
        assertEquals("CONFIRMED", updated.reviewStatus)
        assertEquals(3, updated.finalClassId)
        assertEquals("HIGH", updated.severity)
        assertEquals("Verified", updated.notes)

        val actions = db.reviewActionDao().getActionsForEventOnce(eventId)
        assertEquals(1, actions.count { it.action == "CONFIRMED" })
        assertEquals(1, actions.count { it.action == "RELABELLED" })
        assertEquals(1, actions.count { it.action == "SEVERITY_UPDATED" })
        assertEquals(1, actions.count { it.action == "NOTE_UPDATED" })
    }

    @Test
    fun reactiveStatusQueries_eventByIdFlow_andDismissReopenCountsWorkOnRealRoom() = runBlocking {
        db.scanSessionDao().insertSession(ScanSessionEntity("s-dao", "TRUCK-3", "Ave", 1000L))
        val dao = db.detectionEventDao()
        val id1 = dao.insertEvent(
            DetectionEventEntity(sessionId = "s-dao", capturedAt = 1000L, classId = 0, className = "Longitudinal Crack (D00)", confidence = 0.8f, left = 0f, top = 0f, right = 10f, bottom = 10f)
        )
        val id2 = dao.insertEvent(
            DetectionEventEntity(sessionId = "s-dao", capturedAt = 2000L, classId = 3, className = "Pothole (D40)", confidence = 0.9f, left = 0f, top = 0f, right = 10f, bottom = 10f)
        )
        val repo = RoadInspectionRepository(database = db)

        assertEquals(listOf(id2, id1), dao.getEventsByReviewStatus("pending").first().map { it.eventId })
        assertEquals(2, dao.getTotalHazardsCount().first())
        assertEquals(1, dao.getPotholesCount().first())

        repo.updateReview(id1, status = "CONFIRMED", finalClassId = 3, reviewedAt = 3000L)
        repo.updateReview(id2, status = "DISMISSED", reviewedAt = 4000L)

        assertTrue(dao.getEventsByReviewStatus(ReviewStatus.PENDING.name).first().isEmpty())
        assertEquals(listOf(id1), dao.getEventsByReviewStatus(ReviewStatus.CONFIRMED.name).first().map { it.eventId })
        assertEquals(listOf(id2), dao.getEventsByReviewStatus(ReviewStatus.DISMISSED.name).first().map { it.eventId })
        assertEquals(1, dao.getTotalHazardsCount().first())
        assertEquals(1, dao.getPotholesCount().first())
        assertEquals("CONFIRMED", dao.getEventByIdFlow(id1).first()?.reviewStatus)
        assertEquals(3, dao.getEventByIdFlow(id1).first()?.finalClassId)

        // Reopen dismissed pothole restores it to active counts and PENDING queue
        repo.updateReview(id2, status = "PENDING", reviewedAt = 5000L)
        assertEquals(listOf(id2), dao.getEventsByReviewStatus("PENDING").first().map { it.eventId })
        assertEquals(2, dao.getTotalHazardsCount().first())
        assertEquals(2, dao.getPotholesCount().first())
    }
}
