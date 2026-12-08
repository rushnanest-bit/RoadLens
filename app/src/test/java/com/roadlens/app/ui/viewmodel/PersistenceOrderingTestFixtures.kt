package com.roadlens.app.ui.viewmodel

import android.graphics.Bitmap
import com.roadlens.app.ai.RoadDefectDetector
import com.roadlens.app.data.local.dao.DetectionEventDao
import com.roadlens.app.data.local.dao.ScanSessionDao
import com.roadlens.app.data.local.entity.DetectionEventEntity
import com.roadlens.app.data.local.entity.ScanSessionEntity
import com.roadlens.app.domain.model.DetectionResult
import com.roadlens.app.domain.model.FrameGpsSnapshot
import com.roadlens.app.domain.model.RoadDetection
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow

internal class PersistenceOrderingDetector : RoadDefectDetector {
    override fun isModelLoaded(): Boolean = true
    override fun detectOnly(bitmap: Bitmap): List<RoadDetection> = emptyList()
    override fun detect(bitmap: Bitmap): DetectionResult = DetectionResult(bitmap, emptyList())
    override fun close() = Unit
}

internal class ControllableSessionDao : ScanSessionDao {
    private val rows = linkedMapOf<String, ScanSessionEntity>()
    private val sessionsFlow = MutableStateFlow<List<ScanSessionEntity>>(emptyList())

    val ops = mutableListOf<String>()
    var telemetryDelayQueue = ArrayDeque<CompletableDeferred<Unit>>()
    var statusDelayQueue = ArrayDeque<CompletableDeferred<Unit>>()
    var finishDelayQueue = ArrayDeque<CompletableDeferred<Unit>>()
    var throwOnNextTelemetry: Boolean = false
    var throwOnNextStatus: Boolean = false
    var throwOnNextFinish: Boolean = false
    var rejectNextTelemetry: Boolean = false

    fun currentSession(sessionId: String): ScanSessionEntity? = rows[sessionId]

    override suspend fun insertSession(session: ScanSessionEntity) {
        ops.add("START:${session.status}")
        rows[session.sessionId] = session
        sessionsFlow.value = rows.values.toList()
    }

    override suspend fun updateSession(session: ScanSessionEntity) {
        rows[session.sessionId] = session
        sessionsFlow.value = rows.values.toList()
    }

    override fun getAllSessions(): Flow<List<ScanSessionEntity>> = sessionsFlow
    override suspend fun getSessionById(sessionId: String): ScanSessionEntity? = rows[sessionId]
    override fun getTotalSessionsCount(): Flow<Int> = MutableStateFlow(rows.size)

    override suspend fun finishSession(sessionId: String, status: String, endedAt: Long): Int {
        finishDelayQueue.removeFirstOrNull()?.await()
        if (throwOnNextFinish) {
            throwOnNextFinish = false
            ops.add("FINISH_FAIL:$status")
            throw RuntimeException("Simulated finish write failure")
        }
        ops.add("FINISH:$status")
        val existing = rows[sessionId] ?: return 0
        rows[sessionId] = existing.copy(status = status, endedAt = endedAt)
        sessionsFlow.value = rows.values.toList()
        return 1
    }

    override suspend fun finishSessionWithLocation(sessionId: String, status: String, endedAt: Long, stopLocation: String?): Int {
        finishDelayQueue.removeFirstOrNull()?.await()
        if (throwOnNextFinish) {
            throwOnNextFinish = false
            ops.add("FINISH_FAIL:$status:$stopLocation")
            throw RuntimeException("Simulated finish write failure")
        }
        ops.add("FINISH:$status:$stopLocation")
        val existing = rows[sessionId] ?: return 0
        rows[sessionId] = existing.copy(status = status, endedAt = endedAt, stopLocation = stopLocation)
        sessionsFlow.value = rows.values.toList()
        return 1
    }

    override suspend fun updateSessionStatus(sessionId: String, status: String): Int {
        statusDelayQueue.removeFirstOrNull()?.await()
        if (throwOnNextStatus) {
            throwOnNextStatus = false
            ops.add("STATUS_FAIL:$status")
            throw RuntimeException("Simulated status write failure")
        }
        val existing = rows[sessionId] ?: return 0
        if (existing.status == "COMPLETED") return 0
        ops.add("STATUS:$status")
        rows[sessionId] = existing.copy(status = status)
        sessionsFlow.value = rows.values.toList()
        return 1
    }

    override suspend fun updateSessionTelemetry(sessionId: String, distanceM: Float, validGpsFixCount: Int, totalAnalyzedFrames: Int): Int {
        telemetryDelayQueue.removeFirstOrNull()?.await()
        if (throwOnNextTelemetry) {
            throwOnNextTelemetry = false
            ops.add("TELEMETRY_FAIL:$totalAnalyzedFrames")
            throw RuntimeException("Simulated telemetry write failure")
        }
        if (rejectNextTelemetry) {
            rejectNextTelemetry = false
            ops.add("TELEMETRY_REJECT:$totalAnalyzedFrames")
            return 0
        }
        val existing = rows[sessionId] ?: return 0
        if (existing.status == "COMPLETED") return 0
        ops.add("TELEMETRY:$totalAnalyzedFrames:$validGpsFixCount")
        rows[sessionId] = existing.copy(distanceM = distanceM, validGpsFixCount = validGpsFixCount, totalAnalyzedFrames = totalAnalyzedFrames)
        sessionsFlow.value = rows.values.toList()
        return 1
    }

    override suspend fun deleteSessionById(sessionId: String) {
        rows.remove(sessionId)
        sessionsFlow.value = rows.values.toList()
    }
}

internal class EmptyEventDao : DetectionEventDao {
    private val empty = MutableStateFlow<List<DetectionEventEntity>>(emptyList())
    override suspend fun insertEvent(event: DetectionEventEntity) = 1L
    override suspend fun insertEvents(events: List<DetectionEventEntity>) = Unit
    override suspend fun updateEvent(event: DetectionEventEntity) = Unit
    override fun getEventsForSession(sessionId: String): Flow<List<DetectionEventEntity>> = empty
    override suspend fun getEventsForSessionOnce(sessionId: String) = emptyList<DetectionEventEntity>()
    override fun getAllEvents(): Flow<List<DetectionEventEntity>> = empty
    override fun getEventsByReviewStatusRaw(status: String): Flow<List<DetectionEventEntity>> = empty
    override fun getEventByIdFlow(eventId: Long): Flow<DetectionEventEntity?> = MutableStateFlow(null)
    override suspend fun getEventById(eventId: Long): DetectionEventEntity? = null
    override fun getTotalHazardsCount(): Flow<Int> = MutableStateFlow(0)
    override fun getPotholesCount(): Flow<Int> = MutableStateFlow(0)
    override fun getPendingReviewCount(): Flow<Int> = MutableStateFlow(0)
    override suspend fun updateReviewStatus(eventId: Long, status: String, reviewerClass: String?, notes: String?) = Unit
    override suspend fun updateReviewDetails(eventId: Long, status: String, finalClassId: Int?, reviewerClass: String?, notes: String?, reviewedAt: Long) = Unit
    override suspend fun updateSeverity(eventId: Long, severity: String?, reviewedAt: Long) = Unit
    override suspend fun deleteEventById(eventId: Long) = Unit
    override suspend fun getAllEventsOnce() = emptyList<DetectionEventEntity>()
    override suspend fun getEventsForClusterOnce(clusterId: Long) = emptyList<DetectionEventEntity>()
    override suspend fun updateClusterAssignment(eventId: Long, clusterId: Long?, observationCount: Int) = Unit
    override suspend fun reassignClusterEvents(oldClusterId: Long, newClusterId: Long?, observationCount: Int) = Unit
}

internal fun testGpsSnapshot(lat: Double, lon: Double, tsMs: Long, nanos: Long) =
    FrameGpsSnapshot(lat, lon, 5f, tsMs, tsMs, "GPS", isStale = false, gpsElapsedRealtimeNanos = nanos, frameEntryElapsedRealtimeNanos = nanos)
