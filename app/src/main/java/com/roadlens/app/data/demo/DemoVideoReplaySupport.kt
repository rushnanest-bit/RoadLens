package com.roadlens.app.data.demo

import android.graphics.Bitmap
import com.roadlens.app.ai.RoadDefectDetector
import com.roadlens.app.data.mode.ActiveModeLease
import com.roadlens.app.data.mode.DemoSessionManager
import com.roadlens.app.data.mode.ModeContext
import com.roadlens.app.data.mode.ModeLeaseInvalidException
import com.roadlens.app.data.mode.ModeTransitionInProgressException
import com.roadlens.app.data.repository.DemoRepositoryRetiredException
import com.roadlens.app.data.storage.DemoStorageRetiredException
import com.roadlens.app.data.storage.EvidencePaths
import com.roadlens.app.domain.model.RoadDetection
import com.roadlens.app.domain.util.LiveDetectionDeduplicator
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/**
 * Lease-pinned persistence, bitmap recycling, and retirement guards for [DemoVideoReplayCoordinator].
 */
internal object DemoVideoReplaySupport {

    suspend fun startVideoSession(
        sessionManager: DemoSessionManager,
        startCtx: ModeContext,
        source: DemoVideoSource,
        config: DemoVideoReplayConfig
    ): String = sessionManager.withRepository { repo ->
        ensureLeasedDemoContext(startCtx)
        repo.startSession(
            vehicleLabel = config.vehicleLabel,
            routeLabel = "${config.routeLabelPrefix}: ${source.label}",
            sourceMode = DemoVideoReplayCoordinator.SOURCE_MODE_VIDEO,
            startLocation = source.label
        )
    }

    suspend fun persistAcceptedFrame(
        sessionManager: DemoSessionManager,
        startCtx: ModeContext,
        sessionId: String,
        frameBitmap: Bitmap,
        accepted: List<RoadDetection>,
        eventTimestampMs: Long
    ) = sessionManager.withStorageAndRepository { storage, repo ->
        ensureLeasedDemoContext(startCtx)
        var saved: EvidencePaths? = null
        var committed = false
        try {
            saved = storage.saveDetectionEvidence(sessionId, frameBitmap, accepted, eventTimestampMs)
            repo.recordDetections(
                sessionId = sessionId,
                detections = accepted,
                timestampMs = eventTimestampMs,
                lat = null,
                lon = null,
                accuracy = null,
                evidencePath = saved?.annotatedPath,
                originalEvidencePath = saved?.originalPath,
                gpsTimestampMs = null,
                gpsSnapshot = null
            )
            committed = true
        } finally {
            if (!committed && saved != null) {
                withContext(NonCancellable) { runCatching { storage.deleteEvidence(saved) } }
            }
        }
    }

    suspend fun updateTelemetry(
        sessionManager: DemoSessionManager,
        startCtx: ModeContext,
        sessionId: String,
        processedFrames: Int
    ) {
        sessionManager.withRepository { repo ->
            ensureLeasedDemoContext(startCtx)
            repo.updateSessionTelemetry(sessionId, 0f, 0, processedFrames)
        }
    }

    suspend fun finishVideoSession(
        sessionManager: DemoSessionManager,
        startCtx: ModeContext,
        sessionId: String,
        processedFrames: Int,
        stopLocation: String = "End of Video"
    ) {
        sessionManager.withRepository { repo ->
            ensureLeasedDemoContext(startCtx)
            repo.finishSessionWithTelemetry(
                sessionId = sessionId,
                distanceM = 0f,
                validGpsFixCount = 0,
                totalAnalyzedFrames = processedFrames,
                stopLocation = stopLocation
            )
        }
    }

    suspend fun finalizePartialSessionIfActive(
        sessionManager: DemoSessionManager,
        startCtx: ModeContext,
        sessionId: String?,
        processedFrames: Int,
        stopLocation: String
    ) {
        if (sessionId == null || !sessionManager.isContextActive(startCtx)) return
        withContext(NonCancellable) {
            runCatching {
                if (sessionManager.isContextActive(startCtx)) {
                    finishVideoSession(sessionManager, startCtx, sessionId, processedFrames, stopLocation)
                }
            }
        }
    }

    internal data class FrameProcessOutcome(
        val decoded: Boolean,
        val detectionsPersisted: Int,
        val rawDetections: List<RoadDetection> = emptyList(),
        val imageWidth: Int = 0,
        val imageHeight: Int = 0
    )

    suspend fun processSingleFrame(
        sessionManager: DemoSessionManager,
        startCtx: ModeContext,
        sessionId: String,
        activeVideo: VideoFrameSession,
        framePosMs: Long,
        maxDimensionPx: Int,
        detector: RoadDefectDetector,
        deduplicator: LiveDetectionDeduplicator,
        eventTimestampMs: Long,
        ioDispatcher: CoroutineDispatcher,
        inferenceDispatcher: CoroutineDispatcher,
        bitmapRecycler: (Bitmap?) -> Unit
    ): FrameProcessOutcome {
        var frameBitmap: Bitmap? = null
        try {
            withContext(ioDispatcher) { frameBitmap = activeVideo.extractFrameAt(framePosMs, maxDimensionPx) }
            val bmp = frameBitmap ?: return FrameProcessOutcome(decoded = false, detectionsPersisted = 0)
            if (bmp.isRecycled) return FrameProcessOutcome(decoded = false, detectionsPersisted = 0)
            val frameWidth = bmp.width
            val frameHeight = bmp.height
            val detections = withContext(inferenceDispatcher) {
                currentCoroutineContext().ensureActive()
                detector.detectOnly(bmp)
            }
            currentCoroutineContext().ensureActive()
            ensureDemoActive(sessionManager, startCtx)
            if (detections.isEmpty()) {
                return FrameProcessOutcome(decoded = true, detectionsPersisted = 0, rawDetections = emptyList(), imageWidth = frameWidth, imageHeight = frameHeight)
            }
            val accepted = deduplicator.filterAccepted(sessionId, detections, eventTimestampMs)
            if (accepted.isEmpty()) {
                return FrameProcessOutcome(decoded = true, detectionsPersisted = 0, rawDetections = detections, imageWidth = frameWidth, imageHeight = frameHeight)
            }
            persistAcceptedFrame(sessionManager, startCtx, sessionId, bmp, accepted, eventTimestampMs)
            return FrameProcessOutcome(decoded = true, detectionsPersisted = accepted.size, rawDetections = detections, imageWidth = frameWidth, imageHeight = frameHeight)
        } finally {
            bitmapRecycler(frameBitmap)
        }
    }

    fun ensureDemoActive(sessionManager: DemoSessionManager, startCtx: ModeContext) {
        if (!sessionManager.isContextActive(startCtx)) throw CancellationException("Demo mode exited.")
    }

    suspend fun ensureLeasedDemoContext(startCtx: ModeContext) {
        val leaseCtx = currentCoroutineContext()[ActiveModeLease]?.context
        if (leaseCtx == null || !leaseCtx.isDemo || leaseCtx.generationId != startCtx.generationId) {
            throw CancellationException("Demo mode exited.")
        }
    }

    fun recycleBitmapSafely(bitmap: Bitmap?) {
        if (bitmap != null && !bitmap.isRecycled) runCatching { bitmap.recycle() }
    }

    fun Throwable.isDemoRetirement(): Boolean =
        this is DemoStorageRetiredException || this is DemoRepositoryRetiredException ||
            this is ModeLeaseInvalidException || this is ModeTransitionInProgressException
}
