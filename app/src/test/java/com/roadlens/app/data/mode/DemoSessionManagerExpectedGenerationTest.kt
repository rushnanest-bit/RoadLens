package com.roadlens.app.data.mode

import android.graphics.Bitmap
import com.roadlens.app.data.local.entity.DetectionEventEntity
import com.roadlens.app.data.local.entity.ReviewActionEntity
import com.roadlens.app.data.local.entity.ScanSessionEntity
import com.roadlens.app.data.repository.DemoInMemoryRepository
import com.roadlens.app.data.repository.RoadInspectionDataSource
import com.roadlens.app.data.storage.DemoEvidenceStorage
import com.roadlens.app.data.storage.EvidencePaths
import com.roadlens.app.data.storage.EvidenceStorage
import com.roadlens.app.domain.model.ExportDataSnapshot
import com.roadlens.app.domain.model.FrameGpsSnapshot
import com.roadlens.app.domain.model.ReviewStatus
import com.roadlens.app.domain.model.RoadDetection
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

@OptIn(ExperimentalCoroutinesApi::class)
class DemoSessionManagerExpectedGenerationTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun TestScope.newManager(): DemoSessionManager {
        val filesDir = tempFolder.newFolder("exp_gen_${System.nanoTime()}")
        val demoRoot = File(filesDir, DemoEvidenceStorage.DEMO_EVIDENCE_FOLDER)
        val disp = coroutineContext[CoroutineDispatcher]!!
        return DemoSessionManager(
            productionDataSource = NoOpDataSource(),
            productionEvidenceStorage = NoOpStorage(),
            demoEvidenceRootDir = demoRoot,
            appVersion = "1.0-test",
            modelVersion = "yolo-test",
            ioDispatcher = disp,
            cleanupScope = backgroundScope,
            drainTimeoutMs = 500L,
            demoStorageFactory = { root, runId -> DemoEvidenceStorage(root, demoRunId = runId, ioDispatcher = disp) },
            demoRepositoryFactory = { storage, appV, modelV -> DemoInMemoryRepository(storage, appV, modelV) }
        )
    }

    @Test
    fun exitDemoMode_matchingExpectedGeneration_switchesToLive() = runTest {
        val manager = newManager()
        val demoCtx = (manager.enterDemoMode() as ModeTransitionResult.Switched).context

        val exitResult = manager.exitDemoMode(expectedGenerationId = demoCtx.generationId)
        assertTrue(exitResult is ModeTransitionResult.Switched)
        val liveCtx = (exitResult as ModeTransitionResult.Switched).context
        assertEquals(AppDataMode.LIVE, liveCtx.mode)
        assertTrue(liveCtx.generationId > demoCtx.generationId)
    }

    @Test
    fun exitDemoMode_staleExpectedGenerationAgainstNewerDemoWithActiveScan_doesNotExitOrBlockNewerGen() = runTest {
        val manager = newManager()
        val firstDemo = (manager.enterDemoMode() as ModeTransitionResult.Switched).context
        assertTrue(manager.exitDemoMode() is ModeTransitionResult.Switched)
        val secondDemo = (manager.enterDemoMode() as ModeTransitionResult.Switched).context

        val newerScanToken = manager.tryAcquireScanAdmission()!!
        val staleResult = manager.exitDemoMode(expectedGenerationId = firstDemo.generationId)

        assertTrue(staleResult is ModeTransitionResult.StaleGeneration)
        val stale = staleResult as ModeTransitionResult.StaleGeneration
        assertEquals(firstDemo.generationId, stale.expectedGenerationId)
        assertEquals(secondDemo.generationId, stale.currentContext.generationId)
        assertEquals(AppDataMode.DEMO, manager.currentContext.mode)
        assertEquals(secondDemo.generationId, manager.currentContext.generationId)
        assertFalse(manager.isTransitionAdmissionBlocked())
        assertTrue(manager.hasActiveScan())
        assertTrue(manager.isContextActive(secondDemo))

        newerScanToken.close()
        assertTrue(manager.exitDemoMode(secondDemo.generationId) is ModeTransitionResult.Switched)
    }

    @Test
    fun exitDemoMode_staleExpectedGenerationWhenAlreadyLive_returnsStaleGeneration() = runTest {
        val manager = newManager()
        val demoCtx = (manager.enterDemoMode() as ModeTransitionResult.Switched).context
        val liveCtx = (manager.exitDemoMode() as ModeTransitionResult.Switched).context

        val staleResult = manager.exitDemoMode(expectedGenerationId = demoCtx.generationId)
        assertTrue(staleResult is ModeTransitionResult.StaleGeneration)
        val stale = staleResult as ModeTransitionResult.StaleGeneration
        assertEquals(demoCtx.generationId, stale.expectedGenerationId)
        assertEquals(liveCtx.generationId, stale.currentContext.generationId)
        assertEquals(AppDataMode.LIVE, manager.currentContext.mode)
    }

    private class NoOpDataSource : RoadInspectionDataSource {
        override val totalSessions: Flow<Int> = MutableStateFlow(0)
        override val totalHazards: Flow<Int> = MutableStateFlow(0)
        override val totalPotholes: Flow<Int> = MutableStateFlow(0)
        override val pendingReviews: Flow<Int> = MutableStateFlow(0)
        override suspend fun startSession(vehicleLabel: String, routeLabel: String, sourceMode: String, startLocation: String?, operatorLabel: String?) = "s"
        override suspend fun updateSessionTelemetry(sessionId: String, distanceM: Float, validGpsFixCount: Int, totalAnalyzedFrames: Int) = 1
        override suspend fun updateSessionStatus(sessionId: String, status: String) = 1
        override suspend fun finishSessionWithTelemetry(sessionId: String, distanceM: Float, validGpsFixCount: Int, totalAnalyzedFrames: Int, stopLocation: String?) = Unit
        override suspend fun deleteSession(sessionId: String) = Unit
        override fun getAllSessions(): Flow<List<ScanSessionEntity>> = MutableStateFlow(emptyList())
        override suspend fun getSessionById(sessionId: String): ScanSessionEntity? = null
        override suspend fun recordDetections(sessionId: String, detections: List<RoadDetection>, timestampMs: Long, lat: Double?, lon: Double?, accuracy: Float?, evidencePath: String?, originalEvidencePath: String?, gpsTimestampMs: Long?, gpsSnapshot: FrameGpsSnapshot?) = Unit
        override fun getAllEvents(): Flow<List<DetectionEventEntity>> = MutableStateFlow(emptyList())
        override fun getEventsByReviewStatus(status: ReviewStatus): Flow<List<DetectionEventEntity>> = MutableStateFlow(emptyList())
        override fun getEventByIdFlow(eventId: Long): Flow<DetectionEventEntity?> = MutableStateFlow(null)
        override suspend fun updateReview(eventId: Long, status: String, reviewerClass: String?, notes: String?, finalClassId: Int?, reviewerLabel: String?, reviewedAt: Long, severity: String?, clearSeverity: Boolean) = Unit
        override suspend fun updateSeverity(eventId: Long, severity: String?, reviewerLabel: String?, note: String?, reviewedAt: Long) = Unit
        override fun getReviewActionsForEvent(eventId: Long): Flow<List<ReviewActionEntity>> = MutableStateFlow(emptyList())
        override fun getAllReviewActions(): Flow<List<ReviewActionEntity>> = MutableStateFlow(emptyList())
        override suspend fun getFleetExportSnapshot(): ExportDataSnapshot = ExportDataSnapshot(emptyList(), emptyList(), emptyList())
        override suspend fun getSessionExportSnapshot(sessionId: String): ExportDataSnapshot? = null
    }

    private class NoOpStorage : EvidenceStorage {
        override suspend fun saveDetectionEvidence(sessionId: String, frameBitmap: Bitmap, detections: List<RoadDetection>, timestampMs: Long): EvidencePaths? = null
        override suspend fun deleteEvidence(paths: EvidencePaths?) = Unit
        override suspend fun deleteSessionEvidence(sessionId: String, extraFilePaths: List<String>) = Unit
    }
}
