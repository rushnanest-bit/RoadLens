package com.roadlens.app.data.demo

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.ImageDecoder
import android.graphics.Paint
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import android.os.SystemClock
import android.util.Log
import androidx.core.content.FileProvider
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.roadlens.app.RoadLensApplication
import com.roadlens.app.ai.OnnxYoloDetector
import com.roadlens.app.data.local.RoadLensDatabase
import com.roadlens.app.data.mode.DemoSessionManager
import com.roadlens.app.data.mode.ModeTransitionResult
import com.roadlens.app.data.repository.RoadInspectionDataSource
import com.roadlens.app.data.repository.RoadInspectionRepository
import com.roadlens.app.data.storage.DemoEvidenceStorage
import com.roadlens.app.data.storage.DemoEvidenceStorageHelpers
import com.roadlens.app.data.storage.EvidencePaths
import com.roadlens.app.data.storage.EvidenceStorage
import com.roadlens.app.domain.model.ExportDataSnapshot
import com.roadlens.app.domain.model.FrameGpsSnapshot
import com.roadlens.app.domain.model.ReviewStatus
import com.roadlens.app.domain.model.RoadDetection
import com.roadlens.app.ui.viewmodel.DemoVideoReplayViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class DemoVideoReplayInstrumentedTest {

    private lateinit var context: Context
    private lateinit var tempDir: File

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        tempDir = File(context.cacheDir, "demo_video_inst_${System.currentTimeMillis()}").apply { mkdirs() }
    }

    @After
    fun tearDown() {
        tempDir.deleteRecursively()
    }

    @Test
    fun androidSamplerAndCoordinator_extractRotatedPortraitFramesBoundedAt960_andRunYolo11n() = runBlocking {
        val videoFile = File(tempDir, "portrait_rotated.mp4")
        encodeSyntheticMp4(
            outputFile = videoFile,
            width = 1280,
            height = 720,
            orientationHint = 90,
            frameCount = 24,
            fps = 10
        )

        val sampler = AndroidDemoVideoFrameSampler(context)
        val source = DemoVideoSource.ContentUri(Uri.fromFile(videoFile))
        assertEquals("portrait_rotated.mp4", source.label)

        sampler.openSession(source).use { session ->
            assertTrue("Expected positive duration, got ${session.metadata.durationMs}", session.metadata.durationMs >= 2_000L)
            val bmp = session.extractFrameAt(500L, DemoVideoReplayConfig.DEFAULT_MAX_DIMENSION_PX)
            requireNotNull(bmp) { "Expected decoded upright frame from MediaMetadataRetriever" }
            try {
                assertTrue("Expected upright portrait width < height, got ${bmp.width}x${bmp.height}", bmp.width < bmp.height)
                assertTrue("Expected max dimension <= 960, got ${bmp.width}x${bmp.height}", maxOf(bmp.width, bmp.height) <= 960)
            } finally {
                bmp.recycle()
            }
        }

        val demoRoot = File(tempDir, DemoEvidenceStorage.DEMO_EVIDENCE_FOLDER)
        val sessionManager = DemoSessionManager(
            productionDataSource = NoOpLiveRepo(),
            productionEvidenceStorage = NoOpLiveStorage(),
            demoEvidenceRootDir = demoRoot
        )
        assertTrue(sessionManager.enterDemoMode() is ModeTransitionResult.Switched)

        val detector = OnnxYoloDetector(context)
        try {
            assertTrue("Expected yolo11n.onnx to load", detector.isModelLoaded())
            val coordinator = DemoVideoReplayCoordinator(
                detector = detector,
                sessionManager = sessionManager,
                frameSampler = sampler
            )
            val result = coordinator.replayVideo(source)
            assertTrue("Expected Completed state, got $result", result is DemoVideoReplayState.Completed)
            val completed = result as DemoVideoReplayState.Completed
            assertTrue(completed.processedFrames >= 2)
            assertEquals(completed.totalFrames, completed.processedFrames)

            val repo = sessionManager.withRepository { it }
            val session = repo.getSessionById(completed.sessionId)
            assertEquals("VIDEO", session?.sourceMode)
            assertEquals("COMPLETED", session?.status)
            assertEquals(0, session?.validGpsFixCount)
            assertTrue(repo.getAllEvents().first().all { it.locationSource == "UNLOCATED" && it.latitude == null && it.longitude == null })
        } finally {
            try {
                withContext(NonCancellable) { sessionManager.exitDemoMode() }
            } finally {
                detector.close()
            }
        }
    }

    @Test
    fun ensureSoftwareBitmap_convertsHardwareBitmapToArgb8888_andRunsYoloPreprocessing() {
        val jpgFile = File(tempDir, "hw_frame.jpg")
        val src = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.GRAY) }
        try {
            jpgFile.outputStream().use { src.compress(Bitmap.CompressFormat.JPEG, 90, it) }
        } finally {
            src.recycle()
        }

        val hwBitmap = ImageDecoder.decodeBitmap(ImageDecoder.createSource(jpgFile)) { decoder, _, _ ->
            decoder.allocator = ImageDecoder.ALLOCATOR_HARDWARE
        }
        assertEquals(Bitmap.Config.HARDWARE, hwBitmap.config)

        val swBitmap = VideoFrameSamplingMath.ensureSoftwareBitmap(hwBitmap)
        val detector = OnnxYoloDetector(context)
        try {
            assertEquals(Bitmap.Config.ARGB_8888, swBitmap.config)
            assertTrue("Expected original hardware bitmap to be recycled", hwBitmap.isRecycled)
            detector.detectOnly(swBitmap)
        } finally {
            if (!swBitmap.isRecycled) swBitmap.recycle()
            if (!hwBitmap.isRecycled) hwBitmap.recycle()
            detector.close()
        }
    }

    @Test
    fun viewModelSelectionToContentUri_runsRealReplayInDemoIsolation_andExitsCleanly() = runBlocking {
        val exportsDir = File(context.cacheDir, "exports").apply { mkdirs() }
        val videoFile = File(exportsDir, "replay_e2e_${System.nanoTime()}.mp4")
        encodeSyntheticMp4(
            outputFile = videoFile,
            width = 640,
            height = 480,
            orientationHint = 0,
            frameCount = 24,
            fps = 10
        )
        val contentUri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", videoFile)
        val liveDb = Room.inMemoryDatabaseBuilder(context, RoadLensDatabase::class.java).build()
        val liveStorage = NoOpLiveStorage()
        val liveRepo = RoadInspectionRepository(database = liveDb, evidenceStorage = liveStorage, appVersion = "1.0", modelVersion = "test")
        val demoRoot = File(tempDir, DemoEvidenceStorage.DEMO_EVIDENCE_FOLDER)
        val coordinatorHolder = arrayOfNulls<DemoVideoReplayCoordinator>(1)
        val sessionManager = DemoSessionManager(
            productionDataSource = liveRepo,
            productionEvidenceStorage = liveStorage,
            demoEvidenceRootDir = demoRoot,
            onContextRetired = { retired -> coordinatorHolder[0]?.onModeContextRetired(retired) },
            onModeTransitioned = { next -> coordinatorHolder[0]?.onModeTransitioned(next) }
        )
        val detector = OnnxYoloDetector(context)
        try {
            assertTrue(sessionManager.enterDemoMode() is ModeTransitionResult.Switched)
            val coordinator = DemoVideoReplayCoordinator(
                detector = detector,
                sessionManager = sessionManager,
                frameSampler = AndroidDemoVideoFrameSampler(context)
            ).also { coordinatorHolder[0] = it }
            val viewModel = DemoVideoReplayViewModel(coordinator)

            val resolved = DemoVideoSelectionResolver.forContentResolver(context.contentResolver).resolve(contentUri)
            assertTrue("Expected Valid selection, got $resolved", resolved is DemoVideoSelectionResult.Valid)
            viewModel.onVideoPickerResult(resolved)

            assertTrue(viewModel.startSelectedReplay())
            withTimeout(15_000L) {
                while (viewModel.replayState.value !is DemoVideoReplayState.Completed) {
                    val current = viewModel.replayState.value
                    if (current is DemoVideoReplayState.Failed || current is DemoVideoReplayState.Cancelled) {
                        error("Unexpected terminal replay state: $current")
                    }
                    delay(50L)
                }
            }

            val completed = viewModel.replayState.value as DemoVideoReplayState.Completed
            val demoRepo = sessionManager.withRepository { it }
            val demoSession = demoRepo.getSessionById(completed.sessionId)
            assertEquals("VIDEO", demoSession?.sourceMode)
            assertEquals("COMPLETED", demoSession?.status)
            assertTrue(demoRepo.getAllEvents().first().all {
                it.locationSource == "UNLOCATED" && it.latitude == null && it.longitude == null
            })
            assertEquals(0, liveRepo.getAllSessions().first().size)
            assertEquals(0, liveRepo.getAllEvents().first().size)

            // Second replay interrupted by explicit Demo exit must cancel cleanly and leave LIVE untouched
            val slowJob = coordinator.startReplay(
                DemoVideoSource.ContentUri(contentUri, videoFile.name),
                DemoVideoReplayConfig(sampleIntervalMs = 50L)
            )
            assertTrue(sessionManager.exitDemoMode() is ModeTransitionResult.Switched)
            withTimeout(10_000L) {
                try {
                    slowJob.join()
                } catch (_: CancellationException) {
                }
            }
            // Yield to Main dispatcher so viewModelScope collector finishes clearing selection deterministically
            withContext(Dispatchers.Main) { }
            assertNull(viewModel.videoSelection.value.selection)
            assertNull(viewModel.videoSelection.value.errorMessage)
            assertEquals(0, liveRepo.getAllSessions().first().size)
            assertEquals(0, liveRepo.getAllEvents().first().size)
            assertFalse(demoRoot.walkTopDown().any { it.isFile })

            // Entering a fresh Demo generation resets replay state to Idle and starts with no selected video
            assertTrue(sessionManager.enterDemoMode() is ModeTransitionResult.Switched)
            withContext(Dispatchers.Main) { }
            assertEquals(DemoVideoReplayState.Idle, viewModel.replayState.value)
            assertNull(viewModel.videoSelection.value.selection)
        } finally {
            try {
                withContext(NonCancellable) {
                    if (sessionManager.currentContext.isDemo) sessionManager.exitDemoMode()
                }
            } finally {
                detector.close()
                liveDb.close()
                videoFile.delete()
            }
        }
    }

    @Test
    fun zeroFrameAndUnreadableVideos_failWithoutCompletingAndKeepLiveIsolated() = runBlocking {
        val corruptFile = File(tempDir, "corrupt_video.mp4").apply {
            writeBytes(byteArrayOf(0x00, 0x01, 0x02, 0x03, 0x04))
        }
        val liveDb = Room.inMemoryDatabaseBuilder(context, RoadLensDatabase::class.java).build()
        val liveStorage = NoOpLiveStorage()
        val liveRepo = RoadInspectionRepository(database = liveDb, evidenceStorage = liveStorage, appVersion = "1.0", modelVersion = "test")
        val demoRoot = File(tempDir, DemoEvidenceStorage.DEMO_EVIDENCE_FOLDER)
        val sessionManager = DemoSessionManager(
            productionDataSource = liveRepo,
            productionEvidenceStorage = liveStorage,
            demoEvidenceRootDir = demoRoot
        )
        val detector = OnnxYoloDetector(context)
        try {
            assertTrue(sessionManager.enterDemoMode() is ModeTransitionResult.Switched)

            // 1. Real Android sampler rejects unreadable/corrupt container cleanly
            val androidCoordinator = DemoVideoReplayCoordinator(
                detector = detector,
                sessionManager = sessionManager,
                frameSampler = AndroidDemoVideoFrameSampler(context)
            )
            val corruptResult = androidCoordinator.replayVideo(DemoVideoSource.ContentUri(Uri.fromFile(corruptFile)))
            assertTrue("Expected Failed for corrupt video, got $corruptResult", corruptResult is DemoVideoReplayState.Failed)

            // 2. Positive-duration video returning only null or recycled bitmaps must fail, not complete
            var closed = false
            val zeroDecodedSampler = object : DemoVideoFrameSampler {
                override fun openSession(source: DemoVideoSource): VideoFrameSession = object : VideoFrameSession {
                    override val metadata = DemoVideoMetadata(2_000L, 640, 480, 0, hasVideoTrack = null)
                    override fun extractFrameAt(timeMs: Long, maxDimensionPx: Int): Bitmap? =
                        if (timeMs == 0L) null else Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888).apply { recycle() }
                    override fun close() {
                        closed = true
                    }
                }
            }
            val zeroDecodedCoord = DemoVideoReplayCoordinator(
                detector = detector,
                sessionManager = sessionManager,
                frameSampler = zeroDecodedSampler
            )
            val zeroDecodedResult = zeroDecodedCoord.replayVideo(DemoVideoSource.BundledAsset("samples/unreadable.mp4"))
            assertTrue("Expected Failed when zero frames decode, got $zeroDecodedResult", zeroDecodedResult is DemoVideoReplayState.Failed)
            assertTrue((zeroDecodedResult as DemoVideoReplayState.Failed).message.contains("Could not decode any video frames"))
            assertTrue(closed)
            assertFalse(demoRoot.walkTopDown().any { it.isFile })
            assertEquals(0, liveRepo.getAllSessions().first().size)
            assertEquals(0, liveRepo.getAllEvents().first().size)
        } finally {
            try {
                withContext(NonCancellable) {
                    if (sessionManager.currentContext.isDemo) sessionManager.exitDemoMode()
                }
            } finally {
                detector.close()
                liveDb.close()
                corruptFile.delete()
            }
        }
    }

    @Test
    fun bundledSampleVideo_replaysThroughAppCoordinatorAndYoloInDemoIsolation() = runBlocking {
        val tag = "BundledSampleSmokeTest"
        val app = context.applicationContext as RoadLensApplication
        app.awaitStartupOrphanCleanupForTesting()

        val sessionManager = app.getDemoSessionManager()
        val coordinator = app.getDemoVideoReplayCoordinator()
        val detector = app.getRoadDefectDetector()
        val liveRepo = app.getLiveRepository()

        if (sessionManager.currentContext.isDemo) {
            assertTrue(sessionManager.exitDemoMode() is ModeTransitionResult.Switched)
        }
        assertTrue("Expected real YOLO detector to be loaded", detector.isModelLoaded())

        val liveSessionsBefore = liveRepo.getAllSessions().first()
        val liveEventsBefore = liveRepo.getAllEvents().first()

        val assetPath = "Demo/sample_video.mp4"
        val source = DemoVideoSource.BundledAsset(assetPath)
        assertEquals("sample_video.mp4", source.label)

        // 1. Verify actual APK AssetManager opens the bundled MP4 via openFd() and releases FD
        val afdLength = app.assets.openFd(assetPath).use { afd ->
            assertTrue("Expected positive AssetFileDescriptor length", afd.length > 0L)
            afd.length
        }

        // 2. Verify MediaMetadataRetriever decoding, frame schedule, GOP seek timings, and session closure
        val sampler = AndroidDemoVideoFrameSampler(app)
        var decodedFrames = 0
        var nullFrames = 0
        val frameTimings = mutableListOf<String>()
        val closedSession = sampler.openSession(source).use { frameSession ->
            val meta = frameSession.metadata
            assertTrue("Expected positive duration, got ${meta.durationMs}", meta.durationMs > 0L)
            assertTrue("Expected positive video dimensions, got ${meta.width}x${meta.height}", meta.width > 0 && meta.height > 0)
            assertTrue("Expected video track present or unknown, got ${meta.hasVideoTrack}", meta.hasVideoTrack != false)

            val timestamps = VideoFrameSamplingMath.computeSampleTimestampsMs(meta.durationMs)
            assertTrue("Expected non-empty sampling timestamps", timestamps.isNotEmpty())
            for (tsMs in timestamps) {
                val t0 = SystemClock.elapsedRealtime()
                val bmp = frameSession.extractFrameAt(tsMs, DemoVideoReplayConfig.DEFAULT_MAX_DIMENSION_PX)
                val dt = SystemClock.elapsedRealtime() - t0
                if (bmp != null) {
                    decodedFrames += 1
                    assertEquals(Bitmap.Config.ARGB_8888, bmp.config)
                    assertTrue("Expected bounded <=960 px frame, got ${bmp.width}x${bmp.height}", maxOf(bmp.width, bmp.height) <= 960)
                    frameTimings += "${tsMs}ms:${dt}ms(${bmp.width}x${bmp.height})"
                    bmp.recycle()
                    assertTrue("Expected extracted frame bitmap to recycle", bmp.isRecycled)
                } else {
                    nullFrames += 1
                    frameTimings += "${tsMs}ms:${dt}ms(null)"
                }
            }
            Log.i(
                tag,
                "SAMPLER afdBytes=$afdLength durationMs=${meta.durationMs} raw=${meta.width}x${meta.height} " +
                    "rot=${meta.rotationDegrees} hasVideo=${meta.hasVideoTrack} scheduled=${timestamps.size} " +
                    "decoded=$decodedFrames null=$nullFrames timings=${frameTimings.joinToString(",")}"
            )
            assertTrue("Expected MediaMetadataRetriever to decode at least one frame", decodedFrames > 0)
            frameSession
        }
        assertNull("Expected closed VideoFrameSession to release retriever and return null", closedSession.extractFrameAt(0L, 960))

        // 3. Execute replay through the application-owned coordinator inside isolated Demo Mode
        var demoRunDir: File? = null
        try {
            val entered = sessionManager.enterDemoMode()
            assertTrue("Expected Demo Mode entry to succeed, got $entered", entered is ModeTransitionResult.Switched)
            val demoRunId = (entered as ModeTransitionResult.Switched).context.demoRunId!!
            demoRunDir = File(app.demoEvidenceRootDir(), DemoEvidenceStorageHelpers.sanitizeRunId(demoRunId))
            assertEquals(DemoVideoReplayState.Idle, coordinator.replayState.value)

            val replayStartMs = SystemClock.elapsedRealtime()
            val result = coordinator.replayVideo(source)
            val totalReplayMs = SystemClock.elapsedRealtime() - replayStartMs

            assertTrue("Expected Completed terminal state, got $result", result is DemoVideoReplayState.Completed)
            val completed = result as DemoVideoReplayState.Completed
            assertEquals(completed.totalFrames, completed.processedFrames)

            val demoRepo = sessionManager.withRepository { it }
            val demoSession = demoRepo.getSessionById(completed.sessionId)
            assertEquals("VIDEO", demoSession?.sourceMode)
            assertEquals("COMPLETED", demoSession?.status)
            assertEquals(0, demoSession?.validGpsFixCount)
            assertEquals(completed.processedFrames, demoSession?.totalAnalyzedFrames)

            val allDemoEvents = demoRepo.getAllEvents().first().filter { it.sessionId == completed.sessionId }
            val classSummary = allDemoEvents.groupingBy { "${it.classId}:${it.className}" }.eachCount()
            val confSummary = allDemoEvents.joinToString(",") {
                "${it.className}@${"%.3f".format(it.confidence)}@${it.capturedAt}"
            }
            Log.i(
                tag,
                "REPLAY source=${completed.sourceLabel} durationMs=${completed.durationMs} " +
                    "processed=${completed.processedFrames}/${completed.totalFrames} " +
                    "persisted=${completed.detectionsPersisted} events=${allDemoEvents.size} " +
                    "replayWallMs=$totalReplayMs classes=$classSummary details=[$confSummary]"
            )

            assertEquals(completed.detectionsPersisted, allDemoEvents.size)
            assertTrue(
                "Expected OnnxYoloDetector to persist at least one defect detection on Demo/sample_video.mp4",
                completed.detectionsPersisted > 0
            )
            val timeline = coordinator.analysisTimeline.value
            requireNotNull(timeline) { "Expected populated analysisTimeline on Completed sample replay" }
            assertEquals(completed.processedFrames, timeline.frames.size)
            assertTrue("Expected at least one timeline frame with YOLO detections", timeline.frames.any { it.detections.isNotEmpty() })

            val liveEvidenceDir = File(app.filesDir, "evidence")
            for (event in allDemoEvents) {
                assertEquals("UNLOCATED", event.locationSource)
                assertNull(event.latitude)
                assertNull(event.longitude)
                assertNull(event.gpsAccuracyM)

                val annPath = event.evidencePath
                val origPath = event.originalEvidencePath
                requireNotNull(annPath) { "Expected annotated Demo evidence path" }
                requireNotNull(origPath) { "Expected original Demo evidence path" }
                val annFile = File(annPath)
                val origFile = File(origPath)
                assertTrue("Expected annotated evidence file to exist: $annPath", annFile.isFile && annFile.length() > 0L)
                assertTrue("Expected original evidence file to exist: $origPath", origFile.isFile && origFile.length() > 0L)
                assertTrue(
                    "Expected annotated evidence inside Demo run dir $demoRunDir, was $annPath",
                    DemoEvidenceStorageHelpers.isStrictlyWithin(annFile, demoRunDir)
                )
                assertTrue(
                    "Expected original evidence inside Demo run dir $demoRunDir, was $origPath",
                    DemoEvidenceStorageHelpers.isStrictlyWithin(origFile, demoRunDir)
                )
                assertFalse(DemoEvidenceStorageHelpers.isStrictlyWithin(annFile, liveEvidenceDir))
                assertFalse(DemoEvidenceStorageHelpers.isStrictlyWithin(origFile, liveEvidenceDir))
            }

            // 4. Verify LIVE Room tables were untouched
            assertEquals(liveSessionsBefore, liveRepo.getAllSessions().first())
            assertEquals(liveEventsBefore, liveRepo.getAllEvents().first())

            // 5. Exit Demo Mode and verify timeline, Demo evidence cleanup & LIVE isolation
            assertTrue(sessionManager.exitDemoMode() is ModeTransitionResult.Switched)
            assertNull(coordinator.analysisTimeline.value)
            withTimeout(5_000L) {
                while (demoRunDir.exists()) {
                    delay(25L)
                }
            }
            assertEquals(liveSessionsBefore, liveRepo.getAllSessions().first())
            assertEquals(liveEventsBefore, liveRepo.getAllEvents().first())
        } finally {
            try {
                withContext(NonCancellable) {
                    if (sessionManager.currentContext.isDemo) {
                        sessionManager.exitDemoMode()
                    }
                }
            } finally {
                demoRunDir?.let { dir ->
                    withContext(NonCancellable) {
                        withTimeout(5_000L) {
                            while (dir.exists()) {
                                delay(25L)
                            }
                        }
                    }
                }
            }
        }
    }

    private fun encodeSyntheticMp4(
        outputFile: File,
        width: Int,
        height: Int,
        orientationHint: Int,
        frameCount: Int,
        fps: Int
    ) {
        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, 1_500_000)
            setInteger(MediaFormat.KEY_FRAME_RATE, fps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
        }
        val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        val muxer = MediaMuxer(outputFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4).apply {
            setOrientationHint(orientationHint)
        }
        var surface: android.view.Surface? = null
        var muxerStarted = false
        var trackIndex = -1
        try {
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            surface = codec.createInputSurface()
            codec.start()

            val paint = Paint().apply { color = Color.DKGRAY }
            val boxPaint = Paint().apply { color = Color.GRAY }
            val bufferInfo = MediaCodec.BufferInfo()
            val frameDurationUs = 1_000_000L / fps

            fun drainEncoder(endOfStream: Boolean) {
                if (endOfStream) codec.signalEndOfInputStream()
                val eosTimeoutNs = 10_000_000_000L
                val eosDeadlineNs = if (endOfStream) System.nanoTime() + eosTimeoutNs else Long.MAX_VALUE
                var lastOutputIndex = MediaCodec.INFO_TRY_AGAIN_LATER
                while (true) {
                    check(!endOfStream || System.nanoTime() < eosDeadlineNs) {
                        "Timed out waiting for encoder EOS (frames=${frameCount}, codec=${codec.name}, " +
                            "lastOutputIndex=${lastOutputIndex}, flags=${bufferInfo.flags}, format=${format})"
                    }
                    val outputIndex = codec.dequeueOutputBuffer(bufferInfo, 10_000L)
                    lastOutputIndex = outputIndex
                    when {
                        outputIndex == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                            if (!endOfStream) break
                        }
                        outputIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            check(!muxerStarted)
                            trackIndex = muxer.addTrack(codec.outputFormat)
                            muxer.start()
                            muxerStarted = true
                        }
                        outputIndex >= 0 -> {
                            val encoded = codec.getOutputBuffer(outputIndex) ?: continue
                            if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
                                bufferInfo.size = 0
                            }
                            if (bufferInfo.size != 0 && muxerStarted) {
                                encoded.position(bufferInfo.offset)
                                encoded.limit(bufferInfo.offset + bufferInfo.size)
                                muxer.writeSampleData(trackIndex, encoded, bufferInfo)
                            }
                            codec.releaseOutputBuffer(outputIndex, false)
                            if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) return
                        }
                    }
                }
            }

            for (i in 0 until frameCount) {
                drainEncoder(endOfStream = false)
                val canvas = surface.lockCanvas(null)
                try {
                    canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), paint)
                    canvas.drawCircle(width / 2f, height / 2f, 90f, boxPaint)
                } finally {
                    surface.unlockCanvasAndPost(canvas)
                }
                Thread.sleep((frameDurationUs / 1_000L).coerceAtLeast(10L))
            }
            drainEncoder(endOfStream = true)
        } finally {
            runCatching { surface?.release() }
            runCatching { codec.stop() }
            runCatching { codec.release() }
            if (muxerStarted) runCatching { muxer.stop() }
            runCatching { muxer.release() }
        }
    }

    private class NoOpLiveStorage : EvidenceStorage {
        override suspend fun saveDetectionEvidence(sessionId: String, frameBitmap: android.graphics.Bitmap, detections: List<RoadDetection>, timestampMs: Long): EvidencePaths? = null
        override suspend fun deleteEvidence(paths: EvidencePaths?) = Unit
        override suspend fun deleteSessionEvidence(sessionId: String, extraFilePaths: List<String>) = Unit
    }

    private class NoOpLiveRepo : RoadInspectionDataSource {
        override val totalSessions = MutableStateFlow(0)
        override val totalHazards = MutableStateFlow(0)
        override val totalPotholes = MutableStateFlow(0)
        override val pendingReviews = MutableStateFlow(0)
        override suspend fun startSession(vehicleLabel: String, routeLabel: String, sourceMode: String, startLocation: String?, operatorLabel: String?) = ""
        override suspend fun updateSessionTelemetry(sessionId: String, distanceM: Float, validGpsFixCount: Int, totalAnalyzedFrames: Int) = 0
        override suspend fun updateSessionStatus(sessionId: String, status: String) = 0
        override suspend fun finishSessionWithTelemetry(sessionId: String, distanceM: Float, validGpsFixCount: Int, totalAnalyzedFrames: Int, stopLocation: String?) = Unit
        override suspend fun deleteSession(sessionId: String) = Unit
        override fun getAllSessions() = MutableStateFlow(emptyList<com.roadlens.app.data.local.entity.ScanSessionEntity>())
        override suspend fun getSessionById(sessionId: String) = null
        override suspend fun recordDetections(sessionId: String, detections: List<RoadDetection>, timestampMs: Long, lat: Double?, lon: Double?, accuracy: Float?, evidencePath: String?, originalEvidencePath: String?, gpsTimestampMs: Long?, gpsSnapshot: FrameGpsSnapshot?) = Unit
        override fun getAllEvents() = MutableStateFlow(emptyList<com.roadlens.app.data.local.entity.DetectionEventEntity>())
        override fun getEventsByReviewStatus(status: ReviewStatus) = MutableStateFlow(emptyList<com.roadlens.app.data.local.entity.DetectionEventEntity>())
        override fun getEventByIdFlow(eventId: Long) = MutableStateFlow<com.roadlens.app.data.local.entity.DetectionEventEntity?>(null)
        override suspend fun updateReview(eventId: Long, status: String, reviewerClass: String?, notes: String?, finalClassId: Int?, reviewerLabel: String?, reviewedAt: Long, severity: String?, clearSeverity: Boolean) = Unit
        override suspend fun updateSeverity(eventId: Long, severity: String?, reviewerLabel: String?, note: String?, reviewedAt: Long) = Unit
        override fun getReviewActionsForEvent(eventId: Long) = MutableStateFlow(emptyList<com.roadlens.app.data.local.entity.ReviewActionEntity>())
        override fun getAllReviewActions() = MutableStateFlow(emptyList<com.roadlens.app.data.local.entity.ReviewActionEntity>())
        override suspend fun getFleetExportSnapshot() = ExportDataSnapshot(emptyList(), emptyList(), emptyList())
        override suspend fun getSessionExportSnapshot(sessionId: String): ExportDataSnapshot? = null
    }
}
