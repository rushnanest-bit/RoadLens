package com.roadlens.app.data.demo

import android.graphics.Bitmap
import com.roadlens.app.ai.DetectionResult
import com.roadlens.app.ai.RoadDefectDetector
import com.roadlens.app.data.local.dao.DetectionEventDao
import com.roadlens.app.data.local.entity.DetectionEventEntity
import com.roadlens.app.data.mode.AppDataMode
import com.roadlens.app.data.mode.DemoSessionManager
import com.roadlens.app.data.mode.ModeContext
import com.roadlens.app.data.mode.ModeTransitionResult
import com.roadlens.app.data.repository.DemoInMemoryRepository
import com.roadlens.app.data.repository.RoadInspectionDataSource
import com.roadlens.app.data.storage.DemoEvidenceStorage
import com.roadlens.app.data.storage.EvidencePaths
import com.roadlens.app.data.storage.EvidenceStorage
import com.roadlens.app.domain.model.ExportDataSnapshot
import com.roadlens.app.domain.model.FrameGpsSnapshot
import com.roadlens.app.domain.model.ReviewStatus
import com.roadlens.app.domain.model.RoadDetection
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class DemoVideoReplayCoordinatorTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private companion object {
        const val REPLAY_TEST_TIMEOUT_MS = 30_000L
    }

    @Test
    fun replayVideo_persistsVideoSession_unlocatedDetections_andEvidenceOnlyInDemo() = runBlocking {
        val fx = createFixture()
        assertTrue(fx.sessionManager.enterDemoMode() is ModeTransitionResult.Switched)

        val detectionsByTime = mapOf(
            0L to listOf(pothole(left = 100f)),
            1_000L to emptyList(),
            2_000L to listOf(crack(left = 400f))
        )
        val sampler = FakeVideoFrameSampler(
            durationMs = 3_000L,
            maxDimensionSeen = mutableListOf(),
            onExtract = { _, _ -> dummyBitmap() }
        )
        val detector = FakeDetector { bmp, idx ->
            val ts = idx * 1_000L
            detectionsByTime[ts].orEmpty()
        }
        val recycled = mutableListOf<Bitmap?>()
        val coordinator = DemoVideoReplayCoordinator(
            detector = detector,
            sessionManager = fx.sessionManager,
            frameSampler = sampler,
            ioDispatcher = Dispatchers.Unconfined,
            inferenceDispatcher = Dispatchers.Unconfined,
            clockMs = { 1_700_000_000_000L },
            bitmapRecycler = { recycled.add(it) }
        )

        val result = coordinator.replayVideo(DemoVideoSource.BundledAsset("samples/road.mp4"))
        assertTrue(result is DemoVideoReplayState.Completed)
        val completed = result as DemoVideoReplayState.Completed
        assertEquals(3, completed.processedFrames)
        assertEquals(3, completed.totalFrames)
        assertEquals(2, completed.detectionsPersisted)
        assertEquals(3, detector.detectOnlyCalls)
        assertEquals(0, detector.detectCalls)
        assertEquals(listOf(960, 960, 960), sampler.maxDimensionsRequested)
        assertTrue(sampler.sessionClosed)
        assertEquals(3, recycled.count { it != null })

        val repo = fx.sessionManager.withRepository { it }
        val sessions = repo.getAllSessions().first()
        assertEquals(1, sessions.size)
        val session = sessions.single()
        assertEquals(completed.sessionId, session.sessionId)
        assertEquals("VIDEO", session.sourceMode)
        assertEquals("COMPLETED", session.status)
        assertEquals(3, session.totalAnalyzedFrames)
        assertEquals(0, session.validGpsFixCount)
        assertEquals(0f, session.distanceM, 0.001f)

        val events = repo.getAllEvents().first()
        assertEquals(2, events.size)
        for (ev in events) {
            assertEquals("UNLOCATED", ev.locationSource)
            assertNull(ev.latitude)
            assertNull(ev.longitude)
            assertNull(ev.gpsAccuracyM)
            assertNull(ev.clusterId)
            assertNotNull(ev.evidencePath)
            assertNotNull(ev.originalEvidencePath)
            assertTrue(File(ev.evidencePath!!).exists())
            assertTrue(File(ev.originalEvidencePath!!).exists())
        }
        assertEquals(0, fx.liveRepo.recordedCalls)
        assertEquals(0, fx.liveStorage.savedCalls)
    }

    @Test
    fun replayVideo_emptyDetectionFrames_savesNoEvidenceOrEvents_andCompletes() = runBlocking {
        val fx = createFixture()
        assertTrue(fx.sessionManager.enterDemoMode() is ModeTransitionResult.Switched)

        val sampler = FakeVideoFrameSampler(durationMs = 3_000L, onExtract = { _, _ -> dummyBitmap() })
        val detector = FakeDetector { _, _ -> emptyList() }
        val coordinator = DemoVideoReplayCoordinator(
            detector = detector,
            sessionManager = fx.sessionManager,
            frameSampler = sampler,
            ioDispatcher = Dispatchers.Unconfined,
            inferenceDispatcher = Dispatchers.Unconfined
        )

        val result = coordinator.replayVideo(DemoVideoSource.BundledAsset("samples/clean_road.mp4"))
        assertTrue(result is DemoVideoReplayState.Completed)
        val completed = result as DemoVideoReplayState.Completed
        assertEquals(0, completed.detectionsPersisted)
        assertEquals(3, completed.processedFrames)
        assertTrue(sampler.sessionClosed)

        val repo = fx.sessionManager.withRepository { it }
        assertEquals(1, repo.getAllSessions().first().size)
        assertEquals(0, repo.getAllEvents().first().size)
        val demoRunDir = File(fx.demoRoot, fx.sessionManager.currentContext.demoRunId!!)
        assertFalse(demoRunDir.exists())
    }

    @Test
    fun replayVideo_deduplicatesAdjacentFrames_andAllowsRecaptureAfterInterval() = runBlocking {
        val fx = createFixture()
        assertTrue(fx.sessionManager.enterDemoMode() is ModeTransitionResult.Switched)

        // 12 seconds -> timestamps 0..11000 ms (12 frames). Same pothole visible throughout:
        // t=0ms captured, t=1000..9000ms suppressed, t=10000ms recaptured, t=11000ms suppressed.
        val sampler = FakeVideoFrameSampler(durationMs = 12_000L, onExtract = { _, _ -> dummyBitmap() })
        val detector = FakeDetector { _, _ -> listOf(pothole(left = 120f, top = 200f)) }
        val coordinator = DemoVideoReplayCoordinator(
            detector = detector,
            sessionManager = fx.sessionManager,
            frameSampler = sampler,
            ioDispatcher = Dispatchers.Unconfined,
            inferenceDispatcher = Dispatchers.Unconfined,
            clockMs = { 1_700_000_000_000L }
        )

        val result = coordinator.replayVideo(DemoVideoSource.BundledAsset("samples/long_pothole.mp4")) as DemoVideoReplayState.Completed
        assertEquals(12, result.processedFrames)
        assertEquals(2, result.detectionsPersisted)

        val events = fx.sessionManager.withRepository { it.getAllEvents().first() }
        assertEquals(2, events.size)
        assertEquals(1_700_000_010_000L, events[0].capturedAt)
        assertEquals(1_700_000_000_000L, events[1].capturedAt)
    }

    @Test
    fun replayVideo_midReplayCancellation_stopsProcessing_closesSession_andRecyclesBitmap() = runBlocking {
        val fx = createFixture()
        assertTrue(fx.sessionManager.enterDemoMode() is ModeTransitionResult.Switched)

        val replayGate = BlockingReplayGate("mid-replay cancellation frame")
        val recycled = mutableListOf<Bitmap?>()
        val sampler = FakeVideoFrameSampler(
            durationMs = 5_000L,
            onExtract = { timeMs, _ ->
                if (timeMs == 1_000L) {
                    replayGate.blockUntilReleased()
                }
                dummyBitmap()
            }
        )
        val detector = FakeDetector { _, _ -> listOf(pothole()) }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val coordinator = DemoVideoReplayCoordinator(
            detector = detector,
            sessionManager = fx.sessionManager,
            frameSampler = sampler,
            ioDispatcher = Dispatchers.IO,
            inferenceDispatcher = Dispatchers.Default,
            scope = scope,
            bitmapRecycler = { recycled.add(it) }
        )

        val job = coordinator.startReplay(DemoVideoSource.BundledAsset("samples/cancel.mp4"))
        try {
            replayGate.awaitEntered()
            coordinator.cancelReplay("User cancelled")
            replayGate.release()
            withTimeout(REPLAY_TEST_TIMEOUT_MS) { job.join() }

            assertTrue(job.isCancelled)
            val state = coordinator.replayState.value
            assertTrue(state is DemoVideoReplayState.Cancelled)
            val cancelled = state as DemoVideoReplayState.Cancelled
            assertEquals(1, cancelled.processedFrames)
            assertEquals(5, cancelled.totalFrames)
            assertEquals(1, cancelled.detectionsPersisted)
            assertTrue(sampler.sessionClosed)
            assertEquals(2, recycled.count { it != null })

            val events = fx.sessionManager.withRepository { it.getAllEvents().first() }
            assertEquals(1, events.size)
            assertTrue(File(events.single().evidencePath!!).exists())

            val finalizedSession = fx.sessionManager.withRepository { it.getSessionById(cancelled.sessionId!!) }
            assertNotNull(finalizedSession)
            assertEquals("COMPLETED", finalizedSession!!.status)
            assertNotNull(finalizedSession.endedAt)
            assertEquals(1, finalizedSession.totalAnalyzedFrames)
            assertEquals("Replay Cancelled", finalizedSession.stopLocation)
        } finally {
            replayGate.release()
        }
    }

    @Test
    fun exitDemoModeDuringReplay_cancelsReplay_retiresDemo_andCleansUpEvidence() = runBlocking {
        val fx = createFixture()
        assertTrue(fx.sessionManager.enterDemoMode() is ModeTransitionResult.Switched)
        val demoRunId = fx.sessionManager.currentContext.demoRunId!!
        val demoRunDir = File(fx.demoRoot, demoRunId)

        val replayGate = BlockingReplayGate("demo-exit replay frame")
        val recycled = mutableListOf<Bitmap?>()
        val sampler = FakeVideoFrameSampler(
            durationMs = 4_000L,
            onExtract = { timeMs, _ ->
                if (timeMs == 1_000L) {
                    replayGate.blockUntilReleased()
                }
                dummyBitmap()
            }
        )
        val detector = FakeDetector { _, _ -> listOf(pothole()) }
        lateinit var coordinator: DemoVideoReplayCoordinator
        var finishCallsOnDemoRepo = 0
        var capturedDemoRepo: DemoInMemoryRepository? = null
        val managedSessionManager = DemoSessionManager(
            productionDataSource = fx.liveRepo,
            productionEvidenceStorage = fx.liveStorage,
            demoEvidenceRootDir = fx.demoRoot,
            ioDispatcher = Dispatchers.Unconfined,
            demoStorageFactory = { rootDir, runId ->
                DemoEvidenceStorage(
                    demoEvidenceRootDir = rootDir,
                    demoRunId = runId,
                    ioDispatcher = Dispatchers.Unconfined,
                    annotateBitmap = { bmp, _ -> bmp },
                    bitmapWriter = { _, file -> file.writeBytes(byteArrayOf(1, 2, 3)); true }
                )
            },
            demoRepositoryFactory = { storage, appVer, modelVer ->
                val delegate = DemoInMemoryRepository(storage, appVer, modelVer).also { capturedDemoRepo = it }
                object : RoadInspectionDataSource by delegate {
                    override suspend fun finishSessionWithTelemetry(
                        sessionId: String,
                        distanceM: Float,
                        validGpsFixCount: Int,
                        totalAnalyzedFrames: Int,
                        stopLocation: String?
                    ) {
                        finishCallsOnDemoRepo++
                        delegate.finishSessionWithTelemetry(sessionId, distanceM, validGpsFixCount, totalAnalyzedFrames, stopLocation)
                    }
                }
            },
            onContextRetired = { retired ->
                if (retired.isDemo) capturedDemoRepo?.markRetired()
                coordinator.onModeContextRetired(retired)
            },
            onModeTransitioned = { next -> coordinator.onModeTransitioned(next) }
        )
        assertTrue(managedSessionManager.enterDemoMode() is ModeTransitionResult.Switched)
        val activeRunDir = File(fx.demoRoot, managedSessionManager.currentContext.demoRunId!!)

        coordinator = DemoVideoReplayCoordinator(
            detector = detector,
            sessionManager = managedSessionManager,
            frameSampler = sampler,
            ioDispatcher = Dispatchers.IO,
            inferenceDispatcher = Dispatchers.Default,
            scope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
            bitmapRecycler = { recycled.add(it) }
        )

        val job = coordinator.startReplay(DemoVideoSource.BundledAsset("samples/exit.mp4"))
        try {
            replayGate.awaitEntered()
            assertTrue(activeRunDir.exists())

            val exitResult = managedSessionManager.exitDemoMode()
            assertTrue(exitResult is ModeTransitionResult.Switched)
            assertEquals(AppDataMode.LIVE, (exitResult as ModeTransitionResult.Switched).context.mode)

            replayGate.release()
            withTimeout(REPLAY_TEST_TIMEOUT_MS) { job.join() }

            assertTrue(job.isCancelled)
            assertTrue(coordinator.replayState.value is DemoVideoReplayState.Cancelled)
            assertTrue(sampler.sessionClosed)
            assertTrue(capturedDemoRepo?.isRetired() == true)
            assertEquals(0, finishCallsOnDemoRepo)
            assertEquals(2, recycled.count { it != null })
            assertEquals(0, fx.liveRepo.recordedCalls)
            assertEquals(0, fx.liveStorage.savedCalls)
            assertFalse(demoRunDir.exists())
            withTimeout(2_000L) {
                while (activeRunDir.exists()) yield()
            }
            assertFalse(activeRunDir.exists())
        } finally {
            replayGate.release()
        }
    }

    @Test
    fun replayVideo_errorsReleaseResources_rollbackPartialEvidence_andRejectLiveMode() = runBlocking {
        val fx = createFixture()

        // 1. LIVE mode rejection
        val liveCoordinator = DemoVideoReplayCoordinator(
            detector = FakeDetector { _, _ -> listOf(pothole()) },
            sessionManager = fx.sessionManager,
            frameSampler = FakeVideoFrameSampler(durationMs = 2_000L, onExtract = { _, _ -> dummyBitmap() })
        )
        val liveRes = liveCoordinator.replayVideo(DemoVideoSource.BundledAsset("samples/a.mp4"))
        assertTrue(liveRes is DemoVideoReplayState.Failed)
        assertEquals(0, fx.liveRepo.recordedCalls)

        // 2. Extractor error mid-frame closes session and recycles prior bitmaps
        assertTrue(fx.sessionManager.enterDemoMode() is ModeTransitionResult.Switched)
        val samplerFail = FakeVideoFrameSampler(
            durationMs = 2_000L,
            onExtract = { timeMs, _ ->
                if (timeMs == 1_000L) throw IllegalStateException("Decoder failure")
                dummyBitmap()
            }
        )
        val recycled = mutableListOf<Bitmap?>()
        val failCoord = DemoVideoReplayCoordinator(
            detector = FakeDetector { _, _ -> listOf(pothole()) },
            sessionManager = fx.sessionManager,
            frameSampler = samplerFail,
            ioDispatcher = Dispatchers.Unconfined,
            inferenceDispatcher = Dispatchers.Unconfined,
            bitmapRecycler = { recycled.add(it) }
        )
        val errRes = failCoord.replayVideo(DemoVideoSource.BundledAsset("samples/broken.mp4"))
        assertTrue(errRes is DemoVideoReplayState.Failed)
        val failedState = errRes as DemoVideoReplayState.Failed
        assertEquals(1, failedState.processedFrames)
        assertEquals(1, failedState.detectionsPersisted)
        assertTrue(samplerFail.sessionClosed)
        assertEquals(1, recycled.count { it != null })
        val failedSession = fx.sessionManager.withRepository { it.getSessionById(failedState.sessionId!!) }
        assertNotNull(failedSession)
        assertEquals("COMPLETED", failedSession!!.status)
        assertNotNull(failedSession.endedAt)
        assertEquals(1, failedSession.totalAnalyzedFrames)
        assertEquals("Replay Failed", failedSession.stopLocation)
        assertEquals(1, fx.sessionManager.withRepository { it.getAllEvents().first().size })

        // 3. Detector error still recycles extracted bitmap and closes video session
        val samplerDetectErr = FakeVideoFrameSampler(durationMs = 1_000L, onExtract = { _, _ -> dummyBitmap() })
        val recycledDetectErr = mutableListOf<Bitmap?>()
        val detectFailCoord = DemoVideoReplayCoordinator(
            detector = FakeDetector { _, _ -> throw IllegalStateException("ONNX error") },
            sessionManager = fx.sessionManager,
            frameSampler = samplerDetectErr,
            ioDispatcher = Dispatchers.Unconfined,
            inferenceDispatcher = Dispatchers.Unconfined,
            bitmapRecycler = { recycledDetectErr.add(it) }
        )
        val detectErrRes = detectFailCoord.replayVideo(DemoVideoSource.BundledAsset("samples/onnx_err.mp4"))
        assertTrue(detectErrRes is DemoVideoReplayState.Failed)
        assertTrue(samplerDetectErr.sessionClosed)
        assertEquals(1, recycledDetectErr.count { it != null })

        // 4. Repository recordDetections failure rolls back saved evidence files and releases resources
        val rollbackRoot = tempFolder.newFolder("rollback_root")
        val rollbackDemoRoot = File(rollbackRoot, DemoEvidenceStorage.DEMO_EVIDENCE_FOLDER)
        val failingRepoManager = DemoSessionManager(
            productionDataSource = fx.liveRepo,
            productionEvidenceStorage = fx.liveStorage,
            demoEvidenceRootDir = rollbackDemoRoot,
            ioDispatcher = Dispatchers.Unconfined,
            demoStorageFactory = { rootDir, runId ->
                DemoEvidenceStorage(
                    demoEvidenceRootDir = rootDir,
                    demoRunId = runId,
                    ioDispatcher = Dispatchers.Unconfined,
                    annotateBitmap = { bmp, _ -> bmp },
                    bitmapWriter = { _, file -> file.writeBytes(byteArrayOf(1, 2, 3)); true }
                )
            },
            demoRepositoryFactory = { storage, appVer, modelVer ->
                object : RoadInspectionDataSource by DemoInMemoryRepository(storage, appVer, modelVer) {
                    override suspend fun recordDetections(
                        sessionId: String,
                        detections: List<RoadDetection>,
                        timestampMs: Long,
                        lat: Double?,
                        lon: Double?,
                        accuracy: Float?,
                        evidencePath: String?,
                        originalEvidencePath: String?,
                        gpsTimestampMs: Long?,
                        gpsSnapshot: FrameGpsSnapshot?
                    ) {
                        throw IllegalStateException("Simulated repository write failure")
                    }
                }
            }
        )
        assertTrue(failingRepoManager.enterDemoMode() is ModeTransitionResult.Switched)
        val rollbackRunDir = File(rollbackDemoRoot, failingRepoManager.currentContext.demoRunId!!)
        val samplerRollback = FakeVideoFrameSampler(durationMs = 1_000L, onExtract = { _, _ -> dummyBitmap() })
        val recycledRollback = mutableListOf<Bitmap?>()
        val rollbackCoord = DemoVideoReplayCoordinator(
            detector = FakeDetector { _, _ -> listOf(pothole()) },
            sessionManager = failingRepoManager,
            frameSampler = samplerRollback,
            ioDispatcher = Dispatchers.Unconfined,
            inferenceDispatcher = Dispatchers.Unconfined,
            bitmapRecycler = { recycledRollback.add(it) }
        )
        val rollbackRes = rollbackCoord.replayVideo(DemoVideoSource.BundledAsset("samples/rollback.mp4"))
        assertTrue(rollbackRes is DemoVideoReplayState.Failed)
        assertTrue(samplerRollback.sessionClosed)
        assertEquals(1, recycledRollback.count { it != null })
        val remainingJpgs = rollbackRunDir.walkTopDown().filter { it.isFile && it.extension.equals("jpg", ignoreCase = true) }.toList()
        assertEquals(0, remainingJpgs.size)
    }

    @Test
    fun startReplay_supersedingBlockedReplay_closesPreviousBeforeNext_andNeverOverwritesState() = runBlocking {
        val fx = createFixture()
        assertTrue(fx.sessionManager.enterDemoMode() is ModeTransitionResult.Switched)

        val videoAGate = BlockingReplayGate("video A second frame")
        val lifecycleOrder = mutableListOf<String>()

        val sampler = object : DemoVideoFrameSampler {
            override fun openSession(source: DemoVideoSource): VideoFrameSession {
                synchronized(lifecycleOrder) { lifecycleOrder.add("open:${source.label}") }
                return object : VideoFrameSession {
                    override val metadata = DemoVideoMetadata(3_000L, 1920, 1080, 0)
                    override fun extractFrameAt(timeMs: Long, maxDimensionPx: Int): Bitmap? {
                        if (source.label == "video_a.mp4" && timeMs == 1_000L) {
                            videoAGate.blockUntilReleased()
                        }
                        return dummyBitmap()
                    }
                    override fun close() {
                        synchronized(lifecycleOrder) { lifecycleOrder.add("close:${source.label}") }
                    }
                }
            }
        }
        val coordinator = DemoVideoReplayCoordinator(
            detector = FakeDetector { _, _ -> listOf(pothole()) },
            sessionManager = fx.sessionManager,
            frameSampler = sampler,
            ioDispatcher = Dispatchers.IO,
            inferenceDispatcher = Dispatchers.Default,
            scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        )

        val jobA = coordinator.startReplay(DemoVideoSource.BundledAsset("samples/video_a.mp4"))
        try {
            videoAGate.awaitEntered()
            val jobB = coordinator.startReplay(DemoVideoSource.BundledAsset("samples/video_b.mp4"))
            assertTrue("Starting B must cancel A before releasing its blocked frame", jobA.isCancelled)
            assertEquals(listOf("open:video_a.mp4"), lifecycleOrder)
            videoAGate.release()

            withTimeout(REPLAY_TEST_TIMEOUT_MS) { jobA.join() }
            withTimeout(REPLAY_TEST_TIMEOUT_MS) { jobB.join() }

            assertTrue(jobA.isCancelled)
            assertFalse(jobB.isCancelled)

            // Video A must close strictly before Video B opens its decoder session.
            assertEquals(
                listOf("open:video_a.mp4", "close:video_a.mp4", "open:video_b.mp4", "close:video_b.mp4"),
                lifecycleOrder
            )

            val finalState = coordinator.replayState.value
            assertTrue("Expected Completed(video_b), got $finalState", finalState is DemoVideoReplayState.Completed)
            val completedB = finalState as DemoVideoReplayState.Completed
            assertEquals("video_b.mp4", completedB.sourceLabel)
            assertEquals(3, completedB.processedFrames)

            val sessions = fx.sessionManager.withRepository { it.getAllSessions().first() }
            assertEquals(2, sessions.size)
            val sessionA = sessions.first { it.routeLabel.endsWith("video_a.mp4") }
            val sessionB = sessions.first { it.routeLabel.endsWith("video_b.mp4") }
            assertEquals("COMPLETED", sessionA.status)
            assertEquals(1, sessionA.totalAnalyzedFrames)
            assertEquals("Replay Cancelled", sessionA.stopLocation)
            assertEquals("COMPLETED", sessionB.status)
            assertEquals(3, sessionB.totalAnalyzedFrames)
        } finally {
            videoAGate.release()
        }
    }

    @Test
    fun replayVideo_concurrentDirectCalls_serializeAndSupersedeSafely() = runBlocking {
        val fx = createFixture()
        assertTrue(fx.sessionManager.enterDemoMode() is ModeTransitionResult.Switched)

        val firstGate = BlockingReplayGate("first replay frame")
        val events = mutableListOf<String>()

        val sampler = object : DemoVideoFrameSampler {
            override fun openSession(source: DemoVideoSource): VideoFrameSession {
                synchronized(events) { events.add("open:${source.label}") }
                return object : VideoFrameSession {
                    override val metadata = DemoVideoMetadata(2_000L, 1280, 720, 0)
                    override fun extractFrameAt(timeMs: Long, maxDimensionPx: Int): Bitmap? {
                        if (source.label == "first.mp4" && timeMs == 1_000L) {
                            firstGate.blockUntilReleased()
                        }
                        return dummyBitmap()
                    }
                    override fun close() {
                        synchronized(events) { events.add("close:${source.label}") }
                    }
                }
            }
        }
        val coordinator = DemoVideoReplayCoordinator(
            detector = FakeDetector { _, _ -> listOf(pothole()) },
            sessionManager = fx.sessionManager,
            frameSampler = sampler,
            ioDispatcher = Dispatchers.IO,
            inferenceDispatcher = Dispatchers.Default
        )

        try {
            val call1 = async(Dispatchers.IO) {
                coordinator.replayVideo(DemoVideoSource.BundledAsset("samples/first.mp4"))
            }
            val call2 = try {
                // UNDISPATCHED registers B and supersedes A before suspension on the replay mutex.
                firstGate.awaitEntered()
                async(Dispatchers.IO, start = CoroutineStart.UNDISPATCHED) {
                    coordinator.replayVideo(DemoVideoSource.BundledAsset("samples/second.mp4"))
                }.also {
                    assertEquals(listOf("open:first.mp4"), events)
                }
            } finally {
                firstGate.release()
            }

            var firstCancelled = false
            try {
                withTimeout(REPLAY_TEST_TIMEOUT_MS) { call1.await() }
            } catch (ce: CancellationException) {
                if (!call1.isCancelled || !call1.isCompleted) throw ce
                firstCancelled = true
            }
            val secondResult = withTimeout(REPLAY_TEST_TIMEOUT_MS) { call2.await() }

            assertTrue(firstCancelled)
            assertTrue(secondResult is DemoVideoReplayState.Completed)
            val completedSecond = secondResult as DemoVideoReplayState.Completed
            assertEquals("second.mp4", completedSecond.sourceLabel)
            assertEquals(2, completedSecond.processedFrames)
            assertEquals(listOf("open:first.mp4", "close:first.mp4", "open:second.mp4", "close:second.mp4"), events)
            assertEquals(secondResult, coordinator.replayState.value)

            val sessions = fx.sessionManager.withRepository { it.getAllSessions().first() }
            assertEquals(2, sessions.size)
            val firstSession = sessions.first { it.routeLabel.endsWith("first.mp4") }
            val secondSession = sessions.first { it.routeLabel.endsWith("second.mp4") }
            assertEquals("COMPLETED", firstSession.status)
            assertEquals(1, firstSession.totalAnalyzedFrames)
            assertEquals("Replay Cancelled", firstSession.stopLocation)
            assertEquals("COMPLETED", secondSession.status)
            assertEquals(2, secondSession.totalAnalyzedFrames)
        } finally {
            firstGate.release()
        }
    }

    @Test
    fun startReplay_rapidThreeWaySupersession_whileBlocked_onlyCompletesLatestAndNeverOverwritesState() = runBlocking {
        val fx = createFixture()
        assertTrue(fx.sessionManager.enterDemoMode() is ModeTransitionResult.Switched)

        val videoAGate = BlockingReplayGate("rapid supersession video A frame")
        val lifecycleOrder = mutableListOf<String>()

        val sampler = object : DemoVideoFrameSampler {
            override fun openSession(source: DemoVideoSource): VideoFrameSession {
                synchronized(lifecycleOrder) { lifecycleOrder.add("open:${source.label}") }
                return object : VideoFrameSession {
                    override val metadata = DemoVideoMetadata(3_000L, 1920, 1080, 0)
                    override fun extractFrameAt(timeMs: Long, maxDimensionPx: Int): Bitmap? {
                        if (source.label == "video_a.mp4" && timeMs == 1_000L) {
                            videoAGate.blockUntilReleased()
                        }
                        return dummyBitmap()
                    }
                    override fun close() {
                        synchronized(lifecycleOrder) { lifecycleOrder.add("close:${source.label}") }
                    }
                }
            }
        }
        val coordinator = DemoVideoReplayCoordinator(
            detector = FakeDetector { _, _ -> listOf(pothole()) },
            sessionManager = fx.sessionManager,
            frameSampler = sampler,
            ioDispatcher = Dispatchers.IO,
            inferenceDispatcher = Dispatchers.Default,
            scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        )

        val jobA = coordinator.startReplay(DemoVideoSource.BundledAsset("samples/video_a.mp4"))
        try {
            videoAGate.awaitEntered()
            // Queue B behind A, then supersede it with C while A remains blocked.
            val callB = async(Dispatchers.IO, start = CoroutineStart.UNDISPATCHED) {
                coordinator.replayVideo(DemoVideoSource.BundledAsset("samples/video_b.mp4"))
            }
            val jobC = coordinator.startReplay(DemoVideoSource.BundledAsset("samples/video_c.mp4"))

            var bCancelledWhileBlocked = false
            try {
                withTimeout(REPLAY_TEST_TIMEOUT_MS) { callB.await() }
            } catch (ce: CancellationException) {
                if (!callB.isCancelled || !callB.isCompleted) throw ce
                bCancelledWhileBlocked = true
            }
            assertTrue(bCancelledWhileBlocked)

            videoAGate.release()
            withTimeout(REPLAY_TEST_TIMEOUT_MS) { jobA.join() }
            withTimeout(REPLAY_TEST_TIMEOUT_MS) { jobC.join() }

            assertTrue(jobA.isCancelled)
            assertFalse(jobC.isCancelled)
            assertEquals(
                listOf("open:video_a.mp4", "close:video_a.mp4", "open:video_c.mp4", "close:video_c.mp4"),
                lifecycleOrder
            )

            val finalState = coordinator.replayState.value
            assertTrue("Expected Completed(video_c), got $finalState", finalState is DemoVideoReplayState.Completed)
            assertEquals("video_c.mp4", (finalState as DemoVideoReplayState.Completed).sourceLabel)
            assertEquals(3, finalState.processedFrames)

            val sessions = fx.sessionManager.withRepository { it.getAllSessions().first() }
            assertEquals(2, sessions.size)
            assertTrue(sessions.none { it.routeLabel.endsWith("video_b.mp4") })
            assertEquals("Replay Cancelled", sessions.first { it.routeLabel.endsWith("video_a.mp4") }.stopLocation)
            assertEquals("COMPLETED", sessions.first { it.routeLabel.endsWith("video_c.mp4") }.status)
        } finally {
            videoAGate.release()
        }

        // Also verify rapid fire-and-forget startReplay burst A -> B -> C while A is blocked
        val burstGate = BlockingReplayGate("rapid burst A frame")
        val burstOrder = mutableListOf<String>()
        val burstSampler = object : DemoVideoFrameSampler {
            override fun openSession(source: DemoVideoSource): VideoFrameSession {
                synchronized(burstOrder) { burstOrder.add("open:${source.label}") }
                return object : VideoFrameSession {
                    override val metadata = DemoVideoMetadata(2_000L, 1280, 720, 0)
                    override fun extractFrameAt(timeMs: Long, maxDimensionPx: Int): Bitmap? {
                        if (source.label == "burst_a.mp4" && timeMs == 1_000L) {
                            burstGate.blockUntilReleased()
                        }
                        return dummyBitmap()
                    }
                    override fun close() {
                        synchronized(burstOrder) { burstOrder.add("close:${source.label}") }
                    }
                }
            }
        }
        val burstCoordinator = DemoVideoReplayCoordinator(
            detector = FakeDetector { _, _ -> listOf(pothole()) },
            sessionManager = fx.sessionManager,
            frameSampler = burstSampler,
            ioDispatcher = Dispatchers.IO,
            inferenceDispatcher = Dispatchers.Default,
            scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        )
        val burstJobA = burstCoordinator.startReplay(DemoVideoSource.BundledAsset("samples/burst_a.mp4"))
        try {
            burstGate.awaitEntered()
            val burstJobB = burstCoordinator.startReplay(DemoVideoSource.BundledAsset("samples/burst_b.mp4"))
            val burstJobC = burstCoordinator.startReplay(DemoVideoSource.BundledAsset("samples/burst_c.mp4"))
            burstGate.release()
            withTimeout(REPLAY_TEST_TIMEOUT_MS) { burstJobA.join() }
            withTimeout(REPLAY_TEST_TIMEOUT_MS) { burstJobB.join() }
            withTimeout(REPLAY_TEST_TIMEOUT_MS) { burstJobC.join() }

            assertTrue(burstJobA.isCancelled)
            assertTrue(burstJobB.isCancelled)
            assertFalse(burstJobC.isCancelled)
            assertEquals(
                listOf("open:burst_a.mp4", "close:burst_a.mp4", "open:burst_c.mp4", "close:burst_c.mp4"),
                burstOrder
            )
            val burstFinal = burstCoordinator.replayState.value as DemoVideoReplayState.Completed
            assertEquals("burst_c.mp4", burstFinal.sourceLabel)
        } finally {
            burstGate.release()
        }
    }

    @Test
    fun cancelReplay_whileQueuedBehindBlockedReplay_cancelsQueuedAndPublishesCancelled() = runBlocking {
        val fx = createFixture()
        assertTrue(fx.sessionManager.enterDemoMode() is ModeTransitionResult.Switched)

        val aGate = BlockingReplayGate("queued-cancellation replay A frame")
        val lifecycleOrder = mutableListOf<String>()

        val sampler = object : DemoVideoFrameSampler {
            override fun openSession(source: DemoVideoSource): VideoFrameSession {
                synchronized(lifecycleOrder) { lifecycleOrder.add("open:${source.label}") }
                return object : VideoFrameSession {
                    override val metadata = DemoVideoMetadata(3_000L, 1920, 1080, 0)
                    override fun extractFrameAt(timeMs: Long, maxDimensionPx: Int): Bitmap? {
                        if (source.label == "blocking_a.mp4" && timeMs == 1_000L) {
                            aGate.blockUntilReleased()
                        }
                        return dummyBitmap()
                    }
                    override fun close() {
                        synchronized(lifecycleOrder) { lifecycleOrder.add("close:${source.label}") }
                    }
                }
            }
        }
        val coordinator = DemoVideoReplayCoordinator(
            detector = FakeDetector { _, _ -> listOf(pothole()) },
            sessionManager = fx.sessionManager,
            frameSampler = sampler,
            ioDispatcher = Dispatchers.IO,
            inferenceDispatcher = Dispatchers.Default,
            scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        )

        val jobA = coordinator.startReplay(DemoVideoSource.BundledAsset("samples/blocking_a.mp4"))
        try {
            aGate.awaitEntered()
            assertTrue(coordinator.replayState.value is DemoVideoReplayState.Running)

            // Queue B at replayMutex.withLock, then cancel it while A remains blocked.
            val queuedB = async(Dispatchers.IO, start = CoroutineStart.UNDISPATCHED) {
                coordinator.replayVideo(DemoVideoSource.BundledAsset("samples/queued_b.mp4"))
            }
            coordinator.cancelReplay("Queued replay cancelled")

            var bCancelled = false
            try {
                withTimeout(REPLAY_TEST_TIMEOUT_MS) { queuedB.await() }
            } catch (ce: CancellationException) {
                if (!queuedB.isCancelled) throw ce
                bCancelled = true
            }
            assertTrue(bCancelled)
            assertTrue(queuedB.isCancelled)
            assertTrue(queuedB.isCompleted)

            val cancelledWhileABlocked = coordinator.replayState.value
            assertTrue(
                "Expected Cancelled(queued_b) while A still blocked, got $cancelledWhileABlocked",
                cancelledWhileABlocked is DemoVideoReplayState.Cancelled
            )
            assertEquals("queued_b.mp4", (cancelledWhileABlocked as DemoVideoReplayState.Cancelled).sourceLabel)
            assertEquals("Queued replay cancelled", cancelledWhileABlocked.reason)
            assertNull(cancelledWhileABlocked.sessionId)

            // Release A; its finalization must not overwrite B's Cancelled state.
            aGate.release()
            withTimeout(REPLAY_TEST_TIMEOUT_MS) { jobA.join() }
            assertTrue(jobA.isCancelled)
            assertEquals(listOf("open:blocking_a.mp4", "close:blocking_a.mp4"), lifecycleOrder)
            assertEquals(cancelledWhileABlocked, coordinator.replayState.value)
        } finally {
            aGate.release()
        }

        // Also cover startReplay(B) immediately followed by cancelReplay() while A holds replayMutex
        val a2Gate = BlockingReplayGate("queued-cancellation replay A2 frame")
        val order2 = mutableListOf<String>()
        val sampler2 = object : DemoVideoFrameSampler {
            override fun openSession(source: DemoVideoSource): VideoFrameSession {
                synchronized(order2) { order2.add("open:${source.label}") }
                return object : VideoFrameSession {
                    override val metadata = DemoVideoMetadata(3_000L, 1920, 1080, 0)
                    override fun extractFrameAt(timeMs: Long, maxDimensionPx: Int): Bitmap? {
                        if (source.label == "a2.mp4" && timeMs == 1_000L) {
                            a2Gate.blockUntilReleased()
                        }
                        return dummyBitmap()
                    }
                    override fun close() {
                        synchronized(order2) { order2.add("close:${source.label}") }
                    }
                }
            }
        }
        val coord2 = DemoVideoReplayCoordinator(
            detector = FakeDetector { _, _ -> listOf(pothole()) },
            sessionManager = fx.sessionManager,
            frameSampler = sampler2,
            ioDispatcher = Dispatchers.IO,
            inferenceDispatcher = Dispatchers.Default,
            scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        )
        val jobA2 = coord2.startReplay(DemoVideoSource.BundledAsset("samples/a2.mp4"))
        lateinit var b2State: DemoVideoReplayState
        try {
            a2Gate.awaitEntered()
            val jobB2 = coord2.startReplay(DemoVideoSource.BundledAsset("samples/b2.mp4"))
            coord2.cancelReplay("Cancelled before execution")
            withTimeout(REPLAY_TEST_TIMEOUT_MS) { jobB2.join() }
            assertTrue(jobB2.isCancelled)
            b2State = coord2.replayState.value
            assertTrue("Expected Cancelled(b2), got $b2State", b2State is DemoVideoReplayState.Cancelled)
            assertEquals("b2.mp4", (b2State as DemoVideoReplayState.Cancelled).sourceLabel)
            assertEquals("Cancelled before execution", b2State.reason)
        } finally {
            a2Gate.release()
        }
        withTimeout(REPLAY_TEST_TIMEOUT_MS) { jobA2.join() }
        assertEquals(listOf("open:a2.mp4", "close:a2.mp4"), order2)
        assertEquals(b2State, coord2.replayState.value)
    }

    @Test
    fun startReplay_invalidConfig_publishesFailedForCurrentRun() = runBlocking {
        val fx = createFixture()
        assertTrue(fx.sessionManager.enterDemoMode() is ModeTransitionResult.Switched)
        val coordinator = DemoVideoReplayCoordinator(
            detector = FakeDetector { _, _ -> emptyList() },
            sessionManager = fx.sessionManager,
            frameSampler = FakeVideoFrameSampler(durationMs = 2_000L, onExtract = { _, _ -> dummyBitmap() }),
            ioDispatcher = Dispatchers.Unconfined,
            inferenceDispatcher = Dispatchers.Unconfined
        )

        val job = coordinator.startReplay(
            DemoVideoSource.BundledAsset("samples/invalid-config.mp4"),
            DemoVideoReplayConfig(sampleIntervalMs = 0L)
        )
        withTimeout(REPLAY_TEST_TIMEOUT_MS) { job.join() }

        assertFalse(job.isCancelled)
        assertTrue(job.isCompleted)
        val failed = coordinator.replayState.value as DemoVideoReplayState.Failed
        assertEquals("invalid-config.mp4", failed.sourceLabel)
        assertNull(failed.sessionId)
        assertEquals(0, failed.processedFrames)
        assertEquals("sampleIntervalMs must be positive", failed.message)
    }

    @Test
    fun replayVideo_openSessionFailure_failsCleanlyWithoutCreatingSessionOrLeaking() = runBlocking {
        val fx = createFixture()
        assertTrue(fx.sessionManager.enterDemoMode() is ModeTransitionResult.Switched)

        var openAttempts = 0
        val failingSampler = object : DemoVideoFrameSampler {
            override fun openSession(source: DemoVideoSource): VideoFrameSession {
                openAttempts++
                if (source.label == "corrupt.mp4") {
                    throw IllegalStateException("Corrupt container")
                }
                return FakeVideoFrameSampler(durationMs = 2_000L, onExtract = { _, _ -> dummyBitmap() }).openSession(source)
            }
        }
        val coordinator = DemoVideoReplayCoordinator(
            detector = FakeDetector { _, _ -> listOf(pothole()) },
            sessionManager = fx.sessionManager,
            frameSampler = failingSampler,
            ioDispatcher = Dispatchers.Unconfined,
            inferenceDispatcher = Dispatchers.Unconfined
        )

        val failResult = coordinator.replayVideo(DemoVideoSource.BundledAsset("samples/corrupt.mp4"))
        assertTrue(failResult is DemoVideoReplayState.Failed)
        val failed = failResult as DemoVideoReplayState.Failed
        assertNull(failed.sessionId)
        assertEquals(0, failed.processedFrames)
        assertEquals(0, failed.totalFrames)
        assertEquals(0, failed.detectionsPersisted)
        assertEquals("Corrupt container", failed.message)
        assertEquals(failed, coordinator.replayState.value)
        assertEquals(1, openAttempts)

        val repo = fx.sessionManager.withRepository { it }
        assertEquals(0, repo.getAllSessions().first().size)
        assertEquals(0, repo.getAllEvents().first().size)
        val demoRunDir = File(fx.demoRoot, fx.sessionManager.currentContext.demoRunId!!)
        assertFalse(demoRunDir.exists())

        // Subsequent replay acquires replayMutex and completes cleanly
        val okResult = coordinator.replayVideo(DemoVideoSource.BundledAsset("samples/valid.mp4"))
        assertTrue(okResult is DemoVideoReplayState.Completed)
        assertEquals(2, (okResult as DemoVideoReplayState.Completed).processedFrames)
    }

    @Test
    fun replayVideo_zeroDurationAndAllNullFrames_failCleanlyAndAllowRecovery() = runBlocking {
        val fx = createFixture()
        assertTrue(fx.sessionManager.enterDemoMode() is ModeTransitionResult.Switched)

        // 1. Zero-duration video fails safely without creating session
        val zeroSampler = FakeVideoFrameSampler(durationMs = 0L, onExtract = { _, _ -> dummyBitmap() })
        val coordinator = DemoVideoReplayCoordinator(
            detector = FakeDetector { _, _ -> listOf(pothole()) },
            sessionManager = fx.sessionManager,
            frameSampler = zeroSampler,
            ioDispatcher = Dispatchers.Unconfined,
            inferenceDispatcher = Dispatchers.Unconfined
        )
        val zeroResult = coordinator.replayVideo(DemoVideoSource.BundledAsset("samples/empty.mp4"))
        assertTrue(zeroResult is DemoVideoReplayState.Failed)
        assertTrue(zeroSampler.sessionClosed)
        assertEquals(0, fx.sessionManager.withRepository { it.getAllSessions().first().size })

        // 2. Positive-duration video where every sampled frame returns null must fail, not complete
        val nullSampler = FakeVideoFrameSampler(durationMs = 3_000L, onExtract = { _, _ -> null })
        val nullDetector = FakeDetector { _, _ -> listOf(pothole()) }
        val nullCoord = DemoVideoReplayCoordinator(
            detector = nullDetector,
            sessionManager = fx.sessionManager,
            frameSampler = nullSampler,
            ioDispatcher = Dispatchers.Unconfined,
            inferenceDispatcher = Dispatchers.Unconfined
        )
        val nullResult = nullCoord.replayVideo(DemoVideoSource.BundledAsset("samples/null_frames.mp4"))
        assertTrue("Expected Failed when zero frames decoded, got $nullResult", nullResult is DemoVideoReplayState.Failed)
        val failed = nullResult as DemoVideoReplayState.Failed
        assertEquals("null_frames.mp4", failed.sourceLabel)
        assertEquals(3, failed.processedFrames)
        assertEquals(3, failed.totalFrames)
        assertEquals(0, failed.detectionsPersisted)
        assertTrue(failed.message.contains("Could not decode any video frames"))
        assertEquals(failed, nullCoord.replayState.value)
        assertEquals(0, nullDetector.detectOnlyCalls)
        assertTrue(nullSampler.sessionClosed)

        val repo = fx.sessionManager.withRepository { it }
        val session = repo.getSessionById(failed.sessionId!!)
        assertNotNull(session)
        assertEquals("COMPLETED", session!!.status)
        assertEquals(3, session.totalAnalyzedFrames)
        assertEquals("Replay Failed", session.stopLocation)
        assertEquals(0, repo.getAllEvents().first().size)
        val demoRunDir = File(fx.demoRoot, fx.sessionManager.currentContext.demoRunId!!)
        assertFalse(demoRunDir.exists())
        assertEquals(0, fx.liveRepo.recordedCalls)
        assertEquals(0, fx.liveStorage.savedCalls)

        // 3. Subsequent valid replay after zero-frame failure succeeds
        val recoverySampler = FakeVideoFrameSampler(durationMs = 2_000L, onExtract = { _, _ -> dummyBitmap() })
        val recoveryCoord = DemoVideoReplayCoordinator(
            detector = FakeDetector { _, _ -> listOf(pothole()) },
            sessionManager = fx.sessionManager,
            frameSampler = recoverySampler,
            ioDispatcher = Dispatchers.Unconfined,
            inferenceDispatcher = Dispatchers.Unconfined
        )
        val okResult = recoveryCoord.replayVideo(DemoVideoSource.BundledAsset("samples/recovery.mp4"))
        assertTrue(okResult is DemoVideoReplayState.Completed)
        assertEquals(2, (okResult as DemoVideoReplayState.Completed).processedFrames)
        assertTrue(recoverySampler.sessionClosed)
    }

    @Test
    fun replayVideo_isolatedNullFrames_andZeroDetectionsOnDecodedFrames_complete() = runBlocking {
        val fx = createFixture()
        assertTrue(fx.sessionManager.enterDemoMode() is ModeTransitionResult.Switched)

        // 1. Valid first frame followed by null frames -> Completed
        val recycledHead = mutableListOf<Bitmap?>()
        val headSampler = FakeVideoFrameSampler(
            durationMs = 3_000L,
            onExtract = { timeMs, _ -> if (timeMs == 0L) dummyBitmap() else null }
        )
        val headDetector = FakeDetector { _, _ -> listOf(pothole()) }
        val headCoord = DemoVideoReplayCoordinator(
            detector = headDetector,
            sessionManager = fx.sessionManager,
            frameSampler = headSampler,
            ioDispatcher = Dispatchers.Unconfined,
            inferenceDispatcher = Dispatchers.Unconfined,
            bitmapRecycler = { recycledHead.add(it) }
        )
        val headResult = headCoord.replayVideo(DemoVideoSource.BundledAsset("samples/head_valid.mp4"))
        assertTrue("Expected Completed with one leading valid frame, got $headResult", headResult is DemoVideoReplayState.Completed)
        val headCompleted = headResult as DemoVideoReplayState.Completed
        assertEquals(3, headCompleted.processedFrames)
        assertEquals(1, headCompleted.detectionsPersisted)
        assertEquals(1, headDetector.detectOnlyCalls)
        assertEquals(1, recycledHead.count { it != null })
        assertTrue(headSampler.sessionClosed)

        // 2. Leading null frames followed by one valid frame -> Completed
        val recycledTail = mutableListOf<Bitmap?>()
        val tailSampler = FakeVideoFrameSampler(
            durationMs = 3_000L,
            onExtract = { timeMs, _ -> if (timeMs == 2_000L) dummyBitmap() else null }
        )
        val tailDetector = FakeDetector { _, _ -> listOf(crack()) }
        val tailCoord = DemoVideoReplayCoordinator(
            detector = tailDetector,
            sessionManager = fx.sessionManager,
            frameSampler = tailSampler,
            ioDispatcher = Dispatchers.Unconfined,
            inferenceDispatcher = Dispatchers.Unconfined,
            bitmapRecycler = { recycledTail.add(it) }
        )
        val tailResult = tailCoord.replayVideo(DemoVideoSource.BundledAsset("samples/tail_valid.mp4"))
        assertTrue("Expected Completed with one trailing valid frame, got $tailResult", tailResult is DemoVideoReplayState.Completed)
        val tailCompleted = tailResult as DemoVideoReplayState.Completed
        assertEquals(3, tailCompleted.processedFrames)
        assertEquals(1, tailCompleted.detectionsPersisted)
        assertEquals(1, tailDetector.detectOnlyCalls)
        assertEquals(1, recycledTail.count { it != null })
        assertTrue(tailSampler.sessionClosed)

        // 3. Valid decoded frame(s) with zero YOLO detections still count as decoded and complete
        val zeroDetSampler = FakeVideoFrameSampler(durationMs = 2_000L, onExtract = { _, _ -> dummyBitmap() })
        val zeroDetDetector = FakeDetector { _, _ -> emptyList() }
        val zeroDetCoord = DemoVideoReplayCoordinator(
            detector = zeroDetDetector,
            sessionManager = fx.sessionManager,
            frameSampler = zeroDetSampler,
            ioDispatcher = Dispatchers.Unconfined,
            inferenceDispatcher = Dispatchers.Unconfined
        )
        val zeroDetResult = zeroDetCoord.replayVideo(DemoVideoSource.BundledAsset("samples/no_defects.mp4"))
        assertTrue(zeroDetResult is DemoVideoReplayState.Completed)
        assertEquals(0, (zeroDetResult as DemoVideoReplayState.Completed).detectionsPersisted)
        assertEquals(2, zeroDetDetector.detectOnlyCalls)
        assertTrue(zeroDetSampler.sessionClosed)
    }

    @Test
    fun replayVideo_missingVideoTrackRejected_whileUnknownHasVideoTrackReliesOnDecodeOutcome() = runBlocking {
        val fx = createFixture()
        assertTrue(fx.sessionManager.enterDemoMode() is ModeTransitionResult.Switched)

        // 1. Explicit hasVideoTrack == false rejects immediately without creating a session
        val audioOnlySampler = FakeVideoFrameSampler(
            durationMs = 4_000L,
            hasVideoTrack = false,
            onExtract = { _, _ -> dummyBitmap() }
        )
        val detector = FakeDetector { _, _ -> listOf(pothole()) }
        val coordinator = DemoVideoReplayCoordinator(
            detector = detector,
            sessionManager = fx.sessionManager,
            frameSampler = audioOnlySampler,
            ioDispatcher = Dispatchers.Unconfined,
            inferenceDispatcher = Dispatchers.Unconfined
        )
        val audioOnlyResult = coordinator.replayVideo(DemoVideoSource.BundledAsset("samples/audio_only.m4a"))
        assertTrue(audioOnlyResult is DemoVideoReplayState.Failed)
        val audioFailed = audioOnlyResult as DemoVideoReplayState.Failed
        assertNull(audioFailed.sessionId)
        assertTrue(audioFailed.message.contains("video track"))
        assertTrue(audioOnlySampler.sessionClosed)
        assertEquals(0, detector.detectOnlyCalls)
        assertEquals(0, fx.sessionManager.withRepository { it.getAllSessions().first().size })

        // 2. Unknown hasVideoTrack == null still succeeds when frames decode normally
        val unknownValidSampler = FakeVideoFrameSampler(
            durationMs = 2_000L,
            hasVideoTrack = null,
            onExtract = { _, _ -> dummyBitmap() }
        )
        val unknownValidCoord = DemoVideoReplayCoordinator(
            detector = detector,
            sessionManager = fx.sessionManager,
            frameSampler = unknownValidSampler,
            ioDispatcher = Dispatchers.Unconfined,
            inferenceDispatcher = Dispatchers.Unconfined
        )
        val unknownValidResult = unknownValidCoord.replayVideo(DemoVideoSource.BundledAsset("samples/unknown_valid.mp4"))
        assertTrue(unknownValidResult is DemoVideoReplayState.Completed)
        assertEquals(2, (unknownValidResult as DemoVideoReplayState.Completed).processedFrames)
        assertTrue(unknownValidSampler.sessionClosed)

        // 3. Unknown hasVideoTrack == null fails when zero frames decode
        val unknownZeroSampler = FakeVideoFrameSampler(
            durationMs = 2_000L,
            hasVideoTrack = null,
            onExtract = { _, _ -> null }
        )
        val unknownZeroCoord = DemoVideoReplayCoordinator(
            detector = detector,
            sessionManager = fx.sessionManager,
            frameSampler = unknownZeroSampler,
            ioDispatcher = Dispatchers.Unconfined,
            inferenceDispatcher = Dispatchers.Unconfined
        )
        val unknownZeroResult = unknownZeroCoord.replayVideo(DemoVideoSource.BundledAsset("samples/unknown_unreadable.mp4"))
        assertTrue(unknownZeroResult is DemoVideoReplayState.Failed)
        assertTrue((unknownZeroResult as DemoVideoReplayState.Failed).message.contains("Could not decode any video frames"))
        assertTrue(unknownZeroSampler.sessionClosed)
    }

    @Test
    fun newDemoGeneration_resetsCompletedCancelledAndFailedStatesToIdle_withoutSameGenerationReset() = runBlocking {
        val fx = createFixture()
        var failSampler = false
        var sampler: FakeVideoFrameSampler? = null
        lateinit var coordinator: DemoVideoReplayCoordinator
        val manager = fx.createManagedSessionManager(
            onRetired = { retired -> coordinator.onModeContextRetired(retired) },
            onTransitioned = { next -> coordinator.onModeTransitioned(next) }
        )
        coordinator = DemoVideoReplayCoordinator(
            detector = FakeDetector { _, _ -> listOf(pothole()) },
            sessionManager = manager,
            frameSampler = object : DemoVideoFrameSampler {
                override fun openSession(source: DemoVideoSource): VideoFrameSession {
                    if (failSampler) throw IllegalStateException("Corrupt container")
                    return FakeVideoFrameSampler(durationMs = 2_000L, onExtract = { _, _ -> dummyBitmap() })
                        .also { sampler = it }
                        .openSession(source)
                }
            },
            ioDispatcher = Dispatchers.Unconfined,
            inferenceDispatcher = Dispatchers.Unconfined
        )

        // 1. Completed -> same-gen stays Completed -> exit -> new Demo gen resets to Idle
        assertTrue(manager.enterDemoMode() is ModeTransitionResult.Switched)
        val gen1 = manager.currentContext.generationId
        val completed = coordinator.replayVideo(DemoVideoSource.BundledAsset("samples/gen1.mp4"))
        assertTrue(completed is DemoVideoReplayState.Completed)
        coordinator.onModeTransitioned(manager.currentContext)
        assertEquals(completed, coordinator.replayState.value)

        assertTrue(manager.exitDemoMode() is ModeTransitionResult.Switched)
        assertEquals(completed, coordinator.replayState.value)
        assertTrue(manager.enterDemoMode() is ModeTransitionResult.Switched)
        assertTrue(manager.currentContext.generationId > gen1)
        assertEquals(DemoVideoReplayState.Idle, coordinator.replayState.value)

        // 2. Cancelled -> exit preserves Cancelled -> new Demo gen resets to Idle
        val cancelGate = BlockingReplayGate("cancelled-reset gate")
        assertTrue(manager.exitDemoMode() is ModeTransitionResult.Switched)
        val holder = arrayOfNulls<DemoVideoReplayCoordinator>(1)
        val cancelMgr = fx.createManagedSessionManager(
            onRetired = { retired -> holder[0]?.onModeContextRetired(retired) },
            onTransitioned = { next -> holder[0]?.onModeTransitioned(next) }
        )
        val realCancelCoord = DemoVideoReplayCoordinator(
            detector = FakeDetector { _, _ -> listOf(pothole()) },
            sessionManager = cancelMgr,
            frameSampler = FakeVideoFrameSampler(
                durationMs = 4_000L,
                onExtract = { timeMs, _ ->
                    if (timeMs == 1_000L) cancelGate.blockUntilReleased()
                    dummyBitmap()
                }
            ),
            ioDispatcher = Dispatchers.IO,
            inferenceDispatcher = Dispatchers.Default,
            scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        ).also { holder[0] = it }

        assertTrue(cancelMgr.enterDemoMode() is ModeTransitionResult.Switched)
        val cancelJob = realCancelCoord.startReplay(DemoVideoSource.BundledAsset("samples/cancel.mp4"))
        try {
            cancelGate.awaitEntered()
            assertTrue(cancelMgr.exitDemoMode() is ModeTransitionResult.Switched)
        } finally {
            cancelGate.release()
        }
        withTimeout(REPLAY_TEST_TIMEOUT_MS) { cancelJob.join() }
        assertTrue(realCancelCoord.replayState.value is DemoVideoReplayState.Cancelled)
        assertTrue(cancelMgr.enterDemoMode() is ModeTransitionResult.Switched)
        assertEquals(DemoVideoReplayState.Idle, realCancelCoord.replayState.value)

        // 3. Failed -> exit -> new Demo gen resets to Idle
        assertTrue(manager.enterDemoMode() is ModeTransitionResult.Switched)
        failSampler = true
        val failed = coordinator.replayVideo(DemoVideoSource.BundledAsset("samples/fail.mp4"))
        assertTrue(failed is DemoVideoReplayState.Failed)
        assertTrue(manager.exitDemoMode() is ModeTransitionResult.Switched)
        assertTrue(manager.enterDemoMode() is ModeTransitionResult.Switched)
        assertEquals(DemoVideoReplayState.Idle, coordinator.replayState.value)
        assertTrue(sampler?.sessionClosed != false)
    }

    @Test
    fun retiredGenerationDelayedCompletion_cannotOverwriteNewDemoGenerationIdle_andCleansResources() = runBlocking {
        val fx = createFixture()
        val finishGate = BlockingReplayGate("finishVideoSession delayed completion")
        var blockFinish = true
        val holder = arrayOfNulls<DemoVideoReplayCoordinator>(1)
        val manager = DemoSessionManager(
            productionDataSource = fx.liveRepo,
            productionEvidenceStorage = fx.liveStorage,
            demoEvidenceRootDir = fx.demoRoot,
            ioDispatcher = Dispatchers.Unconfined,
            drainTimeoutMs = 0L,
            demoStorageFactory = { rootDir, runId ->
                DemoEvidenceStorage(
                    demoEvidenceRootDir = rootDir,
                    demoRunId = runId,
                    ioDispatcher = Dispatchers.Unconfined,
                    annotateBitmap = { bmp, _ -> bmp },
                    bitmapWriter = { _, file -> file.writeBytes(byteArrayOf(1, 2, 3)); true }
                )
            },
            demoRepositoryFactory = { storage, appVer, modelVer ->
                val delegate = DemoInMemoryRepository(storage, appVer, modelVer)
                object : RoadInspectionDataSource by delegate {
                    override suspend fun finishSessionWithTelemetry(
                        sessionId: String,
                        distanceM: Float,
                        validGpsFixCount: Int,
                        totalAnalyzedFrames: Int,
                        stopLocation: String?
                    ) {
                        if (blockFinish) finishGate.blockUntilReleased()
                        delegate.finishSessionWithTelemetry(sessionId, distanceM, validGpsFixCount, totalAnalyzedFrames, stopLocation)
                    }
                }
            },
            onContextRetired = { retired -> holder[0]?.onModeContextRetired(retired) },
            onModeTransitioned = { next -> holder[0]?.onModeTransitioned(next) }
        )
        val recycled = mutableListOf<Bitmap?>()
        val sampler = FakeVideoFrameSampler(durationMs = 1_000L, onExtract = { _, _ -> dummyBitmap() })
        val coordinator = DemoVideoReplayCoordinator(
            detector = FakeDetector { _, _ -> listOf(pothole()) },
            sessionManager = manager,
            frameSampler = sampler,
            ioDispatcher = Dispatchers.IO,
            inferenceDispatcher = Dispatchers.Default,
            scope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
            bitmapRecycler = { recycled.add(it) }
        ).also { holder[0] = it }

        assertTrue(manager.enterDemoMode() is ModeTransitionResult.Switched)
        val oldJob = coordinator.startReplay(DemoVideoSource.BundledAsset("samples/stale_complete.mp4"))
        try {
            finishGate.awaitEntered()
            assertTrue(manager.exitDemoMode() is ModeTransitionResult.Switched)
            assertTrue(manager.enterDemoMode() is ModeTransitionResult.Switched)
            assertEquals(DemoVideoReplayState.Idle, coordinator.replayState.value)
        } finally {
            finishGate.release()
        }

        withTimeout(REPLAY_TEST_TIMEOUT_MS) { oldJob.join() }
        assertEquals(DemoVideoReplayState.Idle, coordinator.replayState.value)
        assertTrue(sampler.sessionClosed)
        assertEquals(1, recycled.count { it != null })

        // New Demo generation still executes cleanly to Completed
        blockFinish = false
        val newRes = coordinator.replayVideo(DemoVideoSource.BundledAsset("samples/fresh_gen.mp4"))
        assertTrue(newRes is DemoVideoReplayState.Completed)
    }

    @Test
    fun retiredGenerationDelayedCancellationAndFailure_cannotOverwriteNewDemoGenerationIdleOrActiveRun() = runBlocking {
        val fx = createFixture()
        val holder = arrayOfNulls<DemoVideoReplayCoordinator>(1)
        val manager = fx.createManagedSessionManager(
            onRetired = { retired -> holder[0]?.onModeContextRetired(retired) },
            onTransitioned = { next -> holder[0]?.onModeTransitioned(next) }
        )

        // Part A1: Isolated delayed CancellationException + invokeOnCompletion keeps new generation Idle
        val isolatedGate = BlockingReplayGate("isolated stale cancellation gate")
        val isolatedSampler = FakeVideoFrameSampler(
            durationMs = 3_000L,
            onExtract = { timeMs, _ ->
                if (timeMs == 1_000L) isolatedGate.blockUntilReleased()
                dummyBitmap()
            }
        )
        val isolatedCoord = DemoVideoReplayCoordinator(
            detector = FakeDetector { _, _ -> listOf(pothole()) },
            sessionManager = manager,
            frameSampler = isolatedSampler,
            ioDispatcher = Dispatchers.IO,
            inferenceDispatcher = Dispatchers.Default,
            scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        ).also { holder[0] = it }

        assertTrue(manager.enterDemoMode() is ModeTransitionResult.Switched)
        val isolatedStaleJob = isolatedCoord.startReplay(DemoVideoSource.BundledAsset("samples/isolated_cancel.mp4"))
        try {
            isolatedGate.awaitEntered()
            assertTrue(manager.exitDemoMode() is ModeTransitionResult.Switched)
            assertTrue(manager.enterDemoMode() is ModeTransitionResult.Switched)
            assertEquals(DemoVideoReplayState.Idle, isolatedCoord.replayState.value)
        } finally {
            isolatedGate.release()
        }
        withTimeout(REPLAY_TEST_TIMEOUT_MS) { isolatedStaleJob.join() }
        assertTrue(isolatedStaleJob.isCancelled)
        assertEquals(DemoVideoReplayState.Idle, isolatedCoord.replayState.value)
        assertTrue(isolatedSampler.sessionClosed)
        assertTrue(manager.exitDemoMode() is ModeTransitionResult.Switched)

        // Part A2: Delayed CancellationException + invokeOnCompletion cannot disrupt a newer active run
        val cancelGate = BlockingReplayGate("stale cancellation gate")
        val recycledCancel = mutableListOf<Bitmap?>()
        val cancelSampler = FakeVideoFrameSampler(
            durationMs = 3_000L,
            onExtract = { timeMs, _ ->
                if (timeMs == 1_000L) cancelGate.blockUntilReleased()
                dummyBitmap()
            }
        )
        val cancelCoord = DemoVideoReplayCoordinator(
            detector = FakeDetector { _, _ -> listOf(pothole()) },
            sessionManager = manager,
            frameSampler = cancelSampler,
            ioDispatcher = Dispatchers.IO,
            inferenceDispatcher = Dispatchers.Default,
            scope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
            bitmapRecycler = { recycledCancel.add(it) }
        ).also { holder[0] = it }

        assertTrue(manager.enterDemoMode() is ModeTransitionResult.Switched)
        val staleCancelJob = cancelCoord.startReplay(DemoVideoSource.BundledAsset("samples/stale_cancel.mp4"))
        try {
            cancelGate.awaitEntered()
            assertTrue(manager.exitDemoMode() is ModeTransitionResult.Switched)
            assertTrue(manager.enterDemoMode() is ModeTransitionResult.Switched)
            assertEquals(DemoVideoReplayState.Idle, cancelCoord.replayState.value)

            // Queue a new generation run BEFORE the retired run finishes unwinding
            val freshJob = cancelCoord.startReplay(DemoVideoSource.BundledAsset("samples/new_gen.mp4"))
            cancelGate.release()
            withTimeout(REPLAY_TEST_TIMEOUT_MS) { staleCancelJob.join() }
            withTimeout(REPLAY_TEST_TIMEOUT_MS) { freshJob.join() }

            assertTrue(staleCancelJob.isCancelled)
            assertFalse(freshJob.isCancelled)
            assertTrue(cancelSampler.sessionClosed)
            assertEquals(5, recycledCancel.count { it != null })
            val finalState = cancelCoord.replayState.value
            assertTrue("Expected Completed(new_gen.mp4), got $finalState", finalState is DemoVideoReplayState.Completed)
            assertEquals("new_gen.mp4", (finalState as DemoVideoReplayState.Completed).sourceLabel)
        } finally {
            cancelGate.release()
        }

        // Part B: Delayed failure (non-cancellation exception) after new Demo generation begins cannot publish Failed
        assertTrue(manager.exitDemoMode() is ModeTransitionResult.Switched)
        val failGate = BlockingReplayGate("stale failure gate")
        var throwOnBlockedFrame = true
        val recycledFail = mutableListOf<Bitmap?>()
        val failSampler = FakeVideoFrameSampler(
            durationMs = 2_000L,
            onExtract = { timeMs, _ ->
                if (throwOnBlockedFrame && timeMs == 1_000L) {
                    failGate.blockUntilReleased()
                    throw IllegalStateException("Delayed decoder failure")
                }
                dummyBitmap()
            }
        )
        val failCoord = DemoVideoReplayCoordinator(
            detector = FakeDetector { _, _ -> listOf(pothole()) },
            sessionManager = manager,
            frameSampler = failSampler,
            ioDispatcher = Dispatchers.IO,
            inferenceDispatcher = Dispatchers.Default,
            scope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
            bitmapRecycler = { recycledFail.add(it) }
        ).also { holder[0] = it }

        assertTrue(manager.enterDemoMode() is ModeTransitionResult.Switched)
        val staleFailJob = failCoord.startReplay(DemoVideoSource.BundledAsset("samples/stale_fail.mp4"))
        try {
            failGate.awaitEntered()
            assertTrue(manager.exitDemoMode() is ModeTransitionResult.Switched)
            assertTrue(manager.enterDemoMode() is ModeTransitionResult.Switched)
            assertEquals(DemoVideoReplayState.Idle, failCoord.replayState.value)
        } finally {
            failGate.release()
        }
        withTimeout(REPLAY_TEST_TIMEOUT_MS) { staleFailJob.join() }

        assertEquals(DemoVideoReplayState.Idle, failCoord.replayState.value)
        assertTrue(failSampler.sessionClosed)
        assertEquals(1, recycledFail.count { it != null })
        throwOnBlockedFrame = false
    }

    @Test
    fun staleRegistrationRace_afterNewGenerationEntersAndStarts_rejectsOldRunWithoutCancellingNewRun() = runBlocking {
        val fx = createFixture()
        val holder = arrayOfNulls<DemoVideoReplayCoordinator>(1)
        val manager = fx.createManagedSessionManager(
            onRetired = { retired -> holder[0]?.onModeContextRetired(retired) },
            onTransitioned = { next -> holder[0]?.onModeTransitioned(next) }
        )

        val beforeRegisterGate = BlockingReplayGate("pause after capturing old generation context")
        val freshFrameGate = BlockingReplayGate("hold new generation replay active")
        val openedSources = mutableListOf<String>()
        val sampler = object : DemoVideoFrameSampler {
            override fun openSession(source: DemoVideoSource): VideoFrameSession {
                synchronized(openedSources) { openedSources.add(source.label) }
                return object : VideoFrameSession {
                    override val metadata = DemoVideoMetadata(3_000L, 1280, 720, 0)
                    override fun extractFrameAt(timeMs: Long, maxDimensionPx: Int): Bitmap {
                        if (source.label == "fresh_gen.mp4" && timeMs == 1_000L) {
                            freshFrameGate.blockUntilReleased()
                        }
                        return dummyBitmap()
                    }
                    override fun close() = Unit
                }
            }
        }
        val coordinator = DemoVideoReplayCoordinator(
            detector = FakeDetector { _, _ -> listOf(pothole()) },
            sessionManager = manager,
            frameSampler = sampler,
            ioDispatcher = Dispatchers.IO,
            inferenceDispatcher = Dispatchers.Default,
            scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        ).also { holder[0] = it }

        // 1. Old generation captures ModeContext, then pauses BEFORE acquiring registry lock
        assertTrue(manager.enterDemoMode() is ModeTransitionResult.Switched)
        val gen1 = manager.currentContext.generationId
        coordinator.onContextCapturedBeforeRegisterForTesting = { captured ->
            if (captured.generationId == gen1) {
                beforeRegisterGate.blockUntilReleased()
            }
        }
        val oldStartCall = async(Dispatchers.IO) {
            coordinator.startReplay(DemoVideoSource.BundledAsset("samples/stale_race.mp4"))
        }

        try {
            beforeRegisterGate.awaitEntered()
            coordinator.onContextCapturedBeforeRegisterForTesting = null

            // 2. New generation enters and registers/runs an active replay while old request is paused
            assertTrue(manager.exitDemoMode() is ModeTransitionResult.Switched)
            assertTrue(manager.enterDemoMode() is ModeTransitionResult.Switched)
            assertEquals(DemoVideoReplayState.Idle, coordinator.replayState.value)

            val freshJob = coordinator.startReplay(DemoVideoSource.BundledAsset("samples/fresh_gen.mp4"))
            freshFrameGate.awaitEntered()
            val runningFresh = coordinator.replayState.value
            assertTrue("Expected Running(fresh_gen.mp4), got $runningFresh", runningFresh is DemoVideoReplayState.Running)
            assertEquals("fresh_gen.mp4", (runningFresh as DemoVideoReplayState.Running).sourceLabel)

            // 3. Resume old registration; it must be rejected atomically without cancelling or overwriting freshJob
            beforeRegisterGate.release()
            val oldJob = withTimeout(REPLAY_TEST_TIMEOUT_MS) { oldStartCall.await() }
            withTimeout(REPLAY_TEST_TIMEOUT_MS) { oldJob.join() }

            assertTrue(oldJob.isCancelled)
            assertTrue(freshJob.isActive)
            assertFalse(freshJob.isCancelled)
            assertEquals(runningFresh, coordinator.replayState.value)
            assertFalse(openedSources.contains("stale_race.mp4"))

            // Release freshJob and verify normal completion
            freshFrameGate.release()
            withTimeout(REPLAY_TEST_TIMEOUT_MS) { freshJob.join() }
            val completedFresh = coordinator.replayState.value
            assertTrue(completedFresh is DemoVideoReplayState.Completed)
            assertEquals("fresh_gen.mp4", (completedFresh as DemoVideoReplayState.Completed).sourceLabel)

            // 4. Verify stale registration when new generation is still Idle does not regress latestDemoGenerationId
            assertTrue(manager.exitDemoMode() is ModeTransitionResult.Switched)
            assertTrue(manager.enterDemoMode() is ModeTransitionResult.Switched)
            val gen3 = manager.currentContext.generationId
            val beforeIdleGate = BlockingReplayGate("pause old gen before idle new gen registration")
            coordinator.onContextCapturedBeforeRegisterForTesting = { captured ->
                if (captured.generationId == gen3) beforeIdleGate.blockUntilReleased()
            }
            val staleIdleCall = async(Dispatchers.IO) {
                coordinator.startReplay(DemoVideoSource.BundledAsset("samples/stale_before_idle.mp4"))
            }
            try {
                beforeIdleGate.awaitEntered()
                coordinator.onContextCapturedBeforeRegisterForTesting = null
                assertTrue(manager.exitDemoMode() is ModeTransitionResult.Switched)
                assertTrue(manager.enterDemoMode() is ModeTransitionResult.Switched)
                assertEquals(DemoVideoReplayState.Idle, coordinator.replayState.value)
            } finally {
                beforeIdleGate.release()
            }
            val staleIdleJob = withTimeout(REPLAY_TEST_TIMEOUT_MS) { staleIdleCall.await() }
            withTimeout(REPLAY_TEST_TIMEOUT_MS) { staleIdleJob.join() }
            assertTrue(staleIdleJob.isCancelled)
            assertEquals(DemoVideoReplayState.Idle, coordinator.replayState.value)

            // 5. Same-generation supersession in the new generation still works as designed
            val sameGenGate = BlockingReplayGate("same-generation supersession gate")
            val sameGenSampler = FakeVideoFrameSampler(
                durationMs = 3_000L,
                onExtract = { timeMs, _ ->
                    if (timeMs == 1_000L) sameGenGate.blockUntilReleased()
                    dummyBitmap()
                }
            )
            val sameGenCoord = DemoVideoReplayCoordinator(
                detector = FakeDetector { _, _ -> listOf(pothole()) },
                sessionManager = manager,
                frameSampler = sameGenSampler,
                ioDispatcher = Dispatchers.IO,
                inferenceDispatcher = Dispatchers.Default,
                scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            ).also { holder[0] = it }
            val activeSameGen = sameGenCoord.startReplay(DemoVideoSource.BundledAsset("samples/same_a.mp4"))
            try {
                sameGenGate.awaitEntered()
                val supersederSameGen = sameGenCoord.startReplay(DemoVideoSource.BundledAsset("samples/same_b.mp4"))
                assertTrue(activeSameGen.isCancelled)
                sameGenGate.release()
                withTimeout(REPLAY_TEST_TIMEOUT_MS) { activeSameGen.join() }
                withTimeout(REPLAY_TEST_TIMEOUT_MS) { supersederSameGen.join() }
                assertEquals("same_b.mp4", (sameGenCoord.replayState.value as DemoVideoReplayState.Completed).sourceLabel)
            } finally {
                sameGenGate.release()
            }
        } finally {
            beforeRegisterGate.release()
            freshFrameGate.release()
        }
    }

    @Test
    fun analysisTimeline_retainsRawDetectionsDespiteDeduplication_includesEmptyFrames_andNoBitmaps() = runBlocking {
        val fx = createFixture()
        assertTrue(fx.sessionManager.enterDemoMode() is ModeTransitionResult.Switched)

        val sampler = FakeVideoFrameSampler(durationMs = 4_000L, onExtract = { _, _ -> dummyBitmap() })
        val detector = FakeDetector { _, idx ->
            // Frame 2_000ms has empty detections; frames 0, 1_000, 3_000 see the same pothole
            if (idx == 2) emptyList() else listOf(pothole(left = 120f, top = 200f))
        }
        val coordinator = DemoVideoReplayCoordinator(
            detector = detector,
            sessionManager = fx.sessionManager,
            frameSampler = sampler,
            ioDispatcher = Dispatchers.Unconfined,
            inferenceDispatcher = Dispatchers.Unconfined,
            clockMs = { 1_700_000_000_000L }
        )

        val result = coordinator.replayVideo(DemoVideoSource.BundledAsset("Demo/sample_video.mp4"))
        assertTrue(result is DemoVideoReplayState.Completed)
        val completed = result as DemoVideoReplayState.Completed
        // Deduplicator suppressed frame 1_000 and frame 3_000 from persistence -> only 1 persisted
        assertEquals(1, completed.detectionsPersisted)

        // Timeline must still retain all 4 decoded timestamps including raw detections on deduplicated frames & empty frame
        val timeline = coordinator.analysisTimeline.value
        assertNotNull(timeline)
        assertEquals(listOf(0L, 1_000L, 2_000L, 3_000L), timeline!!.frames.map { it.timestampMs })
        assertEquals(1, timeline.detectionsAt(0L).size)
        assertEquals(1, timeline.detectionsAt(1_000L).size)
        assertTrue(timeline.detectionsAt(2_000L).isEmpty())
        assertEquals(1, timeline.detectionsAt(3_000L).size)
        assertEquals(0, SampledVideoFrameDetections::class.java.declaredFields.count { it.type == Bitmap::class.java })
        assertEquals(0, DemoVideoAnalysisTimeline::class.java.declaredFields.count { it.type == Bitmap::class.java })
    }

    @Test
    fun analysisTimeline_zeroDetectionsStillProducesValidTimeline_whileCancelFailAndDemoExitClearIt() = runBlocking {
        val fx = createFixture()
        val holder = arrayOfNulls<DemoVideoReplayCoordinator>(1)
        val mgr = fx.createManagedSessionManager(
            onRetired = { retired -> holder[0]?.onModeContextRetired(retired) },
            onTransitioned = { next -> holder[0]?.onModeTransitioned(next) }
        )
        assertTrue(mgr.enterDemoMode() is ModeTransitionResult.Switched)

        val sampler = FakeVideoFrameSampler(durationMs = 2_000L, onExtract = { _, _ -> dummyBitmap() })
        val emptyDetector = FakeDetector { _, _ -> emptyList() }
        val coordinator = DemoVideoReplayCoordinator(
            detector = emptyDetector,
            sessionManager = mgr,
            frameSampler = sampler,
            ioDispatcher = Dispatchers.Unconfined,
            inferenceDispatcher = Dispatchers.Unconfined
        ).also { holder[0] = it }

        // 1. Zero-detection video completes with valid timeline
        val completed = coordinator.replayVideo(DemoVideoSource.BundledAsset("Demo/sample_video.mp4"))
        assertTrue(completed is DemoVideoReplayState.Completed)
        val firstTimeline = coordinator.analysisTimeline.value
        assertNotNull(firstTimeline)
        assertEquals(2, firstTimeline!!.frames.size)
        assertTrue(firstTimeline.frames.all { it.detections.isEmpty() })

        // 2. Demo exit clears timeline, and new Demo generation starts with null timeline
        assertTrue(mgr.exitDemoMode() is ModeTransitionResult.Switched)
        assertNull(coordinator.analysisTimeline.value)
        assertTrue(mgr.enterDemoMode() is ModeTransitionResult.Switched)
        assertNull(coordinator.analysisTimeline.value)

        // 3. Failure clears any timeline and never exposes playback
        val failSampler = FakeVideoFrameSampler(durationMs = 2_000L, onExtract = { _, _ -> null })
        val failCoordinator = DemoVideoReplayCoordinator(
            detector = emptyDetector,
            sessionManager = mgr,
            frameSampler = failSampler,
            ioDispatcher = Dispatchers.Unconfined,
            inferenceDispatcher = Dispatchers.Unconfined
        )
        val failed = failCoordinator.replayVideo(DemoVideoSource.BundledAsset("Demo/sample_video.mp4"))
        assertTrue(failed is DemoVideoReplayState.Failed)
        assertNull(failCoordinator.analysisTimeline.value)

        // 4. Mid-run cancellation clears timeline
        val gate = BlockingReplayGate("cancel clears timeline")
        val cancelSampler = FakeVideoFrameSampler(durationMs = 3_000L, onExtract = { ts, _ ->
            if (ts == 1_000L) gate.blockUntilReleased()
            dummyBitmap()
        })
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val cancelCoordinator = DemoVideoReplayCoordinator(
            detector = emptyDetector,
            sessionManager = mgr,
            frameSampler = cancelSampler,
            ioDispatcher = Dispatchers.IO,
            inferenceDispatcher = Dispatchers.IO,
            scope = scope
        )
        val job = cancelCoordinator.startReplay(DemoVideoSource.BundledAsset("Demo/sample_video.mp4"))
        gate.awaitEntered()
        cancelCoordinator.cancelReplay("Cancelled")
        gate.release()
        job.join()
        assertTrue(cancelCoordinator.replayState.value is DemoVideoReplayState.Cancelled)
        assertNull(cancelCoordinator.analysisTimeline.value)
    }

    @Test
    fun exitDemoMode_afterFinishVideoSession_beforeTimelinePublish_neverPublishesCompletedOrTimelineInLive_andAllowsFreshGeneration() = runBlocking {
        val fx = createFixture()
        val holder = arrayOfNulls<DemoVideoReplayCoordinator>(1)
        val manager = fx.createManagedSessionManager(
            onRetired = { retired -> holder[0]?.onModeContextRetired(retired) },
            onTransitioned = { next -> holder[0]?.onModeTransitioned(next) }
        )
        assertTrue(manager.enterDemoMode() is ModeTransitionResult.Switched)

        val beforePublishGate = BlockingReplayGate("pause after finishVideoSession before timeline publish")
        val sampler = FakeVideoFrameSampler(durationMs = 2_000L, onExtract = { _, _ -> dummyBitmap() })
        val coordinator = DemoVideoReplayCoordinator(
            detector = FakeDetector { _, _ -> listOf(pothole()) },
            sessionManager = manager,
            frameSampler = sampler,
            ioDispatcher = Dispatchers.IO,
            inferenceDispatcher = Dispatchers.Default,
            scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        ).also { holder[0] = it }

        coordinator.onBeforeTimelinePublishForTesting = { beforePublishGate.blockUntilReleased() }
        val replayJob = coordinator.startReplay(DemoVideoSource.BundledAsset("Demo/sample_video.mp4"))
        try {
            beforePublishGate.awaitEntered()

            // Demo session has already finished in Demo repo, so exitDemoMode() switches to LIVE immediately
            val exitResult = manager.exitDemoMode()
            assertTrue(exitResult is ModeTransitionResult.Switched)
            assertEquals(AppDataMode.LIVE, manager.currentContext.mode)
            assertNull(coordinator.analysisTimeline.value)
        } finally {
            coordinator.onBeforeTimelinePublishForTesting = null
            beforePublishGate.release()
        }

        withTimeout(REPLAY_TEST_TIMEOUT_MS) { replayJob.join() }

        // Must never publish Completed or a non-null timeline while in LIVE mode
        val postExitState = coordinator.replayState.value
        assertFalse("Completed must not publish after Demo exit, got $postExitState", postExitState is DemoVideoReplayState.Completed)
        assertTrue("Expected Cancelled after Demo exit, got $postExitState", postExitState is DemoVideoReplayState.Cancelled)
        assertEquals("Demo mode exited.", (postExitState as DemoVideoReplayState.Cancelled).reason)
        assertNull(coordinator.analysisTimeline.value)
        assertEquals(0, fx.liveRepo.recordedCalls)
        assertEquals(0, fx.liveStorage.savedCalls)
        assertTrue(sampler.sessionClosed)

        // Fresh Demo generation enters cleanly as Idle and completes with a generation-matched timeline
        assertTrue(manager.enterDemoMode() is ModeTransitionResult.Switched)
        val newGenId = manager.currentContext.generationId
        assertEquals(DemoVideoReplayState.Idle, coordinator.replayState.value)
        assertNull(coordinator.analysisTimeline.value)

        val freshResult = coordinator.replayVideo(DemoVideoSource.BundledAsset("Demo/sample_video.mp4"))
        assertTrue(freshResult is DemoVideoReplayState.Completed)
        val freshTimeline = coordinator.analysisTimeline.value
        assertNotNull(freshTimeline)
        assertEquals(newGenId, freshTimeline!!.generationId)
    }

    private class BlockingReplayGate(private val description: String) {
        val entered = CompletableDeferred<Unit>()
        private val releaseSignal = CompletableDeferred<Unit>()
        private val releaseLatch = CountDownLatch(1).also { latch ->
            releaseSignal.invokeOnCompletion { latch.countDown() }
        }

        fun blockUntilReleased() {
            entered.complete(Unit)
            check(releaseLatch.await(REPLAY_TEST_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
                "Timed out waiting for $description to be released."
            }
        }

        suspend fun awaitEntered() {
            withTimeout(REPLAY_TEST_TIMEOUT_MS) { entered.await() }
        }

        fun release() {
            releaseSignal.complete(Unit)
        }
    }

    private fun createFixture(): TestFixture {
        val root = tempFolder.newFolder("app_files")
        val demoRoot = File(root, DemoEvidenceStorage.DEMO_EVIDENCE_FOLDER)
        val liveRepo = RecordingLiveRepo()
        val liveStorage = RecordingLiveStorage()
        return TestFixture(demoRoot, liveRepo, liveStorage)
    }

    private inner class TestFixture(
        val demoRoot: File,
        val liveRepo: RecordingLiveRepo,
        val liveStorage: RecordingLiveStorage
    ) {
        val sessionManager = createSessionManager {}

        fun createSessionManager(onRetired: (ModeContext) -> Unit): DemoSessionManager =
            createManagedSessionManager(onRetired = onRetired)

        fun createManagedSessionManager(
            onRetired: (ModeContext) -> Unit = {},
            onTransitioned: (ModeContext) -> Unit = {}
        ): DemoSessionManager = DemoSessionManager(
            productionDataSource = liveRepo,
            productionEvidenceStorage = liveStorage,
            demoEvidenceRootDir = demoRoot,
            ioDispatcher = Dispatchers.Unconfined,
            demoStorageFactory = { rootDir, runId ->
                DemoEvidenceStorage(
                    demoEvidenceRootDir = rootDir,
                    demoRunId = runId,
                    ioDispatcher = Dispatchers.Unconfined,
                    annotateBitmap = { bmp, _ -> bmp },
                    bitmapWriter = { _, file -> file.writeBytes(byteArrayOf(1, 2, 3)); true }
                )
            },
            demoRepositoryFactory = { storage, appVer, modelVer ->
                DemoInMemoryRepository(storage, appVer, modelVer)
            },
            onContextRetired = onRetired,
            onModeTransitioned = onTransitioned
        )
    }

    private class FakeVideoFrameSampler(
        private val durationMs: Long,
        val maxDimensionSeen: MutableList<Int> = mutableListOf(),
        private val hasVideoTrack: Boolean? = null,
        private val onExtract: (Long, Int) -> Bitmap?
    ) : DemoVideoFrameSampler {
        val maxDimensionsRequested = maxDimensionSeen
        var sessionClosed = false

        override fun openSession(source: DemoVideoSource): VideoFrameSession = object : VideoFrameSession {
            override val metadata = DemoVideoMetadata(durationMs, 1920, 1080, 90, hasVideoTrack)
            override fun extractFrameAt(timeMs: Long, maxDimensionPx: Int): Bitmap? {
                maxDimensionSeen.add(maxDimensionPx)
                return onExtract(timeMs, maxDimensionPx)
            }
            override fun close() {
                sessionClosed = true
            }
        }
    }

    private class FakeDetector(
        private val onDetect: (Bitmap, Int) -> List<RoadDetection>
    ) : RoadDefectDetector {
        var detectOnlyCalls = 0
        var detectCalls = 0

        override fun isModelLoaded(): Boolean = true
        override fun detectOnly(bitmap: Bitmap): List<RoadDetection> {
            val idx = detectOnlyCalls++
            return onDetect(bitmap, idx)
        }
        override fun detect(bitmap: Bitmap): DetectionResult {
            detectCalls++
            return DetectionResult(bitmap, emptyList())
        }
        override fun close() = Unit
    }

    private class RecordingLiveStorage : EvidenceStorage {
        var savedCalls = 0
        override suspend fun saveDetectionEvidence(
            sessionId: String,
            frameBitmap: Bitmap,
            detections: List<RoadDetection>,
            timestampMs: Long
        ): EvidencePaths? {
            savedCalls++
            return null
        }
        override suspend fun deleteEvidence(paths: EvidencePaths?) = Unit
        override suspend fun deleteSessionEvidence(sessionId: String, extraFilePaths: List<String>) = Unit
    }

    private class RecordingLiveRepo : RoadInspectionDataSource {
        var recordedCalls = 0
        override val totalSessions: Flow<Int> = MutableStateFlow(0)
        override val totalHazards: Flow<Int> = MutableStateFlow(0)
        override val totalPotholes: Flow<Int> = MutableStateFlow(0)
        override val pendingReviews: Flow<Int> = MutableStateFlow(0)
        override suspend fun startSession(vehicleLabel: String, routeLabel: String, sourceMode: String, startLocation: String?, operatorLabel: String?): String {
            recordedCalls++
            return "live-should-never-run"
        }
        override suspend fun updateSessionTelemetry(sessionId: String, distanceM: Float, validGpsFixCount: Int, totalAnalyzedFrames: Int) = 0
        override suspend fun updateSessionStatus(sessionId: String, status: String) = 0
        override suspend fun finishSessionWithTelemetry(sessionId: String, distanceM: Float, validGpsFixCount: Int, totalAnalyzedFrames: Int, stopLocation: String?) {
            recordedCalls++
        }
        override suspend fun deleteSession(sessionId: String) = Unit
        override fun getAllSessions() = MutableStateFlow(emptyList<com.roadlens.app.data.local.entity.ScanSessionEntity>())
        override suspend fun getSessionById(sessionId: String) = null
        override suspend fun recordDetections(sessionId: String, detections: List<RoadDetection>, timestampMs: Long, lat: Double?, lon: Double?, accuracy: Float?, evidencePath: String?, originalEvidencePath: String?, gpsTimestampMs: Long?, gpsSnapshot: FrameGpsSnapshot?) {
            recordedCalls++
        }
        override fun getAllEvents() = MutableStateFlow(emptyList<DetectionEventEntity>())
        override fun getEventsByReviewStatus(status: ReviewStatus) = MutableStateFlow(emptyList<DetectionEventEntity>())
        override fun getEventByIdFlow(eventId: Long) = MutableStateFlow<DetectionEventEntity?>(null)
        override suspend fun updateReview(eventId: Long, status: String, reviewerClass: String?, notes: String?, finalClassId: Int?, reviewerLabel: String?, reviewedAt: Long, severity: String?, clearSeverity: Boolean) = Unit
        override suspend fun updateSeverity(eventId: Long, severity: String?, reviewerLabel: String?, note: String?, reviewedAt: Long) = Unit
        override fun getReviewActionsForEvent(eventId: Long) = MutableStateFlow(emptyList<com.roadlens.app.data.local.entity.ReviewActionEntity>())
        override fun getAllReviewActions() = MutableStateFlow(emptyList<com.roadlens.app.data.local.entity.ReviewActionEntity>())
        override suspend fun getFleetExportSnapshot() = ExportDataSnapshot(emptyList(), emptyList(), emptyList())
        override suspend fun getSessionExportSnapshot(sessionId: String): ExportDataSnapshot? = null
    }

    private fun pothole(left: Float = 100f, top: Float = 150f): RoadDetection = RoadDetection(
        classIndex = 3, className = "Pothole", confidence = 0.88f,
        left = left, top = top, right = left + 80f, bottom = top + 60f,
        imageWidth = 960, imageHeight = 540
    )

    private fun crack(left: Float = 300f, top: Float = 120f): RoadDetection = RoadDetection(
        classIndex = 0, className = "Longitudinal Crack", confidence = 0.77f,
        left = left, top = top, right = left + 70f, bottom = top + 90f,
        imageWidth = 960, imageHeight = 540
    )

    private fun dummyBitmap(): Bitmap {
        val unsafeClass = Class.forName("sun.misc.Unsafe")
        val field = unsafeClass.getDeclaredField("theUnsafe").apply { isAccessible = true }
        val unsafe = field.get(null)
        return unsafeClass.getMethod("allocateInstance", Class::class.java)
            .invoke(unsafe, Bitmap::class.java) as Bitmap
    }
}
