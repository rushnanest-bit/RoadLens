package com.roadlens.app.data.repository

import android.graphics.Bitmap
import com.roadlens.app.data.local.dao.DetectionEventDao
import com.roadlens.app.data.local.dao.ScanSessionDao
import com.roadlens.app.data.local.entity.DetectionEventEntity
import com.roadlens.app.data.local.entity.ScanSessionEntity
import com.roadlens.app.data.storage.EvidencePaths
import com.roadlens.app.data.storage.EvidenceStorage
import com.roadlens.app.domain.model.RoadDetection
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests for RoadInspectionRepository evidence path persistence and safe session cleanup.
 * Strictly under 200 lines per project engineering rules.
 */
class RoadInspectionRepositoryEvidenceTest {

    private class FakeSessionDao : ScanSessionDao {
        val sessions = mutableListOf<ScanSessionEntity>()
        var failDelete: Boolean = false
        override suspend fun insertSession(session: ScanSessionEntity) { sessions.add(session) }
        override suspend fun updateSession(session: ScanSessionEntity) = Unit
        override fun getAllSessions(): Flow<List<ScanSessionEntity>> = flow { emit(sessions.toList()) }
        override suspend fun getSessionById(sessionId: String): ScanSessionEntity? =
            sessions.firstOrNull { it.sessionId == sessionId }
        override fun getTotalSessionsCount(): Flow<Int> = flow { emit(sessions.size) }
        override suspend fun finishSession(sessionId: String, status: String, endedAt: Long) = Unit
        override suspend fun finishSessionWithLocation(sessionId: String, status: String, endedAt: Long, stopLocation: String?) = Unit
        override suspend fun updateSessionStatus(sessionId: String, status: String) = Unit
        override suspend fun updateSessionTelemetry(sessionId: String, distanceM: Float, validGpsFixCount: Int, totalAnalyzedFrames: Int) = Unit
        override suspend fun deleteSessionById(sessionId: String) {
            if (failDelete) error("DB delete error")
            sessions.removeAll { it.sessionId == sessionId }
        }
    }

    private class FakeEventDao(private val sessionDao: FakeSessionDao) : DetectionEventDao {
        val events = mutableListOf<DetectionEventEntity>()
        override suspend fun insertEvent(event: DetectionEventEntity): Long = 1L
        override suspend fun insertEvents(events: List<DetectionEventEntity>) { this.events.addAll(events) }
        override suspend fun updateEvent(event: DetectionEventEntity) = Unit
        override fun getEventsForSession(sessionId: String): Flow<List<DetectionEventEntity>> =
            flow { emit(events.filter { it.sessionId == sessionId }) }
        override suspend fun getEventsForSessionOnce(sessionId: String): List<DetectionEventEntity> =
            events.filter { it.sessionId == sessionId }
        override fun getAllEvents(): Flow<List<DetectionEventEntity>> = flow { emit(events.toList()) }
        override fun getEventsByReviewStatusRaw(status: String): Flow<List<DetectionEventEntity>> =
            flow { emit(events.filter { it.reviewStatus == status }) }
        override fun getEventByIdFlow(eventId: Long): Flow<DetectionEventEntity?> =
            flow { emit(events.firstOrNull { it.eventId == eventId }) }
        override suspend fun getEventById(eventId: Long): DetectionEventEntity? =
            events.firstOrNull { it.eventId == eventId }
        override fun getTotalHazardsCount(): Flow<Int> = flow { emit(events.size) }
        override fun getPotholesCount(): Flow<Int> = flow { emit(events.count { it.classId == 3 }) }
        override fun getPendingReviewCount(): Flow<Int> = flow { emit(events.count { it.reviewStatus == "PENDING" }) }
        override suspend fun updateReviewStatus(eventId: Long, status: String, reviewerClass: String?, notes: String?) = Unit
        override suspend fun updateReviewDetails(
            eventId: Long,
            status: String,
            finalClassId: Int?,
            reviewerClass: String?,
            notes: String?,
            reviewedAt: Long
        ) = Unit
        override suspend fun updateSeverity(eventId: Long, severity: String?, reviewedAt: Long) = Unit
        override suspend fun deleteEventById(eventId: Long) {
            events.removeAll { it.eventId == eventId }
        }
        override suspend fun getAllEventsOnce(): List<DetectionEventEntity> = events.toList()
        override suspend fun getEventsForClusterOnce(clusterId: Long): List<DetectionEventEntity> = events.filter { it.clusterId == clusterId }
        override suspend fun updateClusterAssignment(eventId: Long, clusterId: Long?, observationCount: Int) = Unit
        override suspend fun reassignClusterEvents(oldClusterId: Long, newClusterId: Long?, observationCount: Int) = Unit
        fun cascadeDeleteFor(sessionId: String) {
            if (sessionDao.sessions.none { it.sessionId == sessionId }) {
                events.removeAll { it.sessionId == sessionId }
            }
        }
    }

    private class RecordingEvidenceStorage(var throwOnDelete: Boolean = false) : EvidenceStorage {
        val deletedSessions = mutableListOf<Pair<String, List<String>>>()
        override suspend fun saveDetectionEvidence(sessionId: String, frameBitmap: Bitmap, detections: List<RoadDetection>, timestampMs: Long): EvidencePaths? = null
        override suspend fun deleteEvidence(paths: EvidencePaths?) = Unit
        override suspend fun deleteSessionEvidence(sessionId: String, extraFilePaths: List<String>) {
            if (throwOnDelete) throw RuntimeException("IO error")
            deletedSessions.add(sessionId to extraFilePaths)
        }
    }

    @Test
    fun recordDetections_persistsBothAnnotatedAndOriginalPaths_orNulls() = runBlocking {
        val sDao = FakeSessionDao()
        val eDao = FakeEventDao(sDao)
        val repo = RoadInspectionRepository(injectedSessionDao = sDao, injectedEventDao = eDao)

        val det = RoadDetection(3, "Pothole (D40)", 0.9f, 10f, 10f, 50f, 50f, 640, 480)
        repo.recordDetections(
            sessionId = "s1",
            detections = listOf(det),
            timestampMs = 1000L,
            evidencePath = "/tmp/ann.jpg",
            originalEvidencePath = "/tmp/orig.jpg"
        )
        repo.recordDetections(sessionId = "s1", detections = listOf(det), timestampMs = 2000L)

        assertEquals(2, eDao.events.size)
        assertEquals("/tmp/ann.jpg", eDao.events[0].evidencePath)
        assertEquals("/tmp/orig.jpg", eDao.events[0].originalEvidencePath)
        assertNull(eDao.events[1].evidencePath)
        assertNull(eDao.events[1].originalEvidencePath)
    }

    @Test
    fun deleteSession_cleansUpDatabaseAndEvidenceFiles() = runBlocking {
        val sDao = FakeSessionDao()
        val eDao = FakeEventDao(sDao)
        val storage = RecordingEvidenceStorage()
        val repo = RoadInspectionRepository(injectedSessionDao = sDao, injectedEventDao = eDao, evidenceStorage = storage)

        val sid = repo.startSession("V1", "R1", "CAMERA")
        val det = RoadDetection(3, "Pothole (D40)", 0.9f, 10f, 10f, 50f, 50f, 640, 480)
        repo.recordDetections(sid, listOf(det), 1000L, evidencePath = "/e/ann.jpg", originalEvidencePath = "/e/orig.jpg")

        repo.deleteSession(sid)
        eDao.cascadeDeleteFor(sid)

        assertTrue(sDao.sessions.isEmpty())
        assertTrue(eDao.events.isEmpty())
        assertEquals(1, storage.deletedSessions.size)
        assertEquals(sid, storage.deletedSessions[0].first)
        assertEquals(listOf("/e/ann.jpg", "/e/orig.jpg"), storage.deletedSessions[0].second)
    }

    @Test
    fun deleteSession_whenStorageCleanupFails_doesNotCrashAfterDbDelete() = runBlocking {
        val sDao = FakeSessionDao()
        val eDao = FakeEventDao(sDao)
        val storage = RecordingEvidenceStorage(throwOnDelete = true)
        val repo = RoadInspectionRepository(injectedSessionDao = sDao, injectedEventDao = eDao, evidenceStorage = storage)

        val sid = repo.startSession("V1", "R1", "CAMERA")
        repo.deleteSession(sid)

        assertTrue(sDao.sessions.isEmpty())
    }
}
