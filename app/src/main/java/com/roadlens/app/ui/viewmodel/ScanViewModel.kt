package com.roadlens.app.ui.viewmodel

import android.graphics.Bitmap
import android.net.Uri
import androidx.annotation.VisibleForTesting
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.roadlens.app.ai.RoadDefectDetector
import com.roadlens.app.data.mode.DemoSessionManager
import com.roadlens.app.data.repository.RoadInspectionDataSource
import com.roadlens.app.data.storage.EvidenceStorage
import com.roadlens.app.domain.model.DatasetLabSubMode
import com.roadlens.app.domain.model.FrameGpsSnapshot
import com.roadlens.app.domain.model.RoadDetection
import com.roadlens.app.domain.model.ScanOperationalMode
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/** ViewModel managing RoadLens scanning workflows, live evidence capture, and persistence (<= 200 lines). */
class ScanViewModel private constructor(
    private val detector: RoadDefectDetector, repository: RoadInspectionDataSource?, evidenceStorage: EvidenceStorage?,
    persistenceScope: CoroutineScope?, sessionManager: DemoSessionManager?, evidenceScope: CoroutineScope?, allowDatasetLabWithoutSessionManager: Boolean,
) : ViewModel() {

    constructor(
        detector: RoadDefectDetector, repository: RoadInspectionDataSource? = null, evidenceStorage: EvidenceStorage? = null,
        persistenceScope: CoroutineScope? = null, sessionManager: DemoSessionManager? = null, evidenceScope: CoroutineScope? = null,
    ) : this(detector, repository, evidenceStorage, persistenceScope, sessionManager, evidenceScope, false)

    private val _uiState = MutableStateFlow(ScanScreenUiState())
    val uiState: StateFlow<ScanScreenUiState> = _uiState.asStateFlow()
    internal val attachedDetector: RoadDefectDetector get() = detector
    internal val attachedSessionManager: DemoSessionManager? = sessionManager
    private val scanLifecycleLock = Any()
    private val activeImageRequestId = AtomicLong(0L)
    private val evidenceCoordinator = LiveEvidenceCoordinator(repository, evidenceStorage, sessionManager = sessionManager)
    private val telemetryTracker = SessionTelemetryTracker()
    private val admissionCoordinator = ScanAdmissionCoordinator(evidenceScope, ViewModelGenerationHelper.currentGenerationId(sessionManager))
    private val persistenceQueue = SessionPersistenceQueue(
        persistenceScope ?: CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
        repository, cancelScopeOnDrain = persistenceScope == null, sessionManager = sessionManager,
        onAttemptOutcome = admissionCoordinator::recordAttemptOutcome
    )
    private val generationCoordinator = ScanGenerationCoordinator(sessionManager, allowDatasetLabWithoutSessionManager, ::resetForGeneration)
    @Volatile private var currentSessionToken: Long = 0L
    @Volatile private var isStoppingOrStopped: Boolean = true
    @VisibleForTesting internal var stopRequestOverrideForTesting: (() -> Unit)? = null
    internal val activeTrackerForTesting: ScanAdmissionTracker? get() = admissionCoordinator.currentTrackerFor(currentSessionToken)
    internal fun hasActiveOrDrainingWorkForTesting(): Boolean = admissionCoordinator.hasActiveOrDrainingWork()
    internal fun cameraScanLifecycleState(): CameraScanLifecycleState { generationCoordinator.ensureCurrentGeneration(); return admissionCoordinator.lifecycleState() }
    fun canUseDatasetLab(): Boolean = generationCoordinator.canUseDatasetLab()

    init { launchScanRepositoryFlows(viewModelScope, repository, sessionManager, generationCoordinator, _uiState) }
    private fun resetForGeneration(nextGenId: Long) {
        synchronized(scanLifecycleLock) { isStoppingOrStopped = true; currentSessionToken = 0L }
        activeImageRequestId.incrementAndGet()
        telemetryTracker.reset(); evidenceCoordinator.reset(null); admissionCoordinator.onGenerationChanged(nextGenId)
        _uiState.update { it.resetForGenerationChange() }
    }
    fun setOperationalMode(mode: ScanOperationalMode) {
        generationCoordinator.ensureCurrentGeneration()
        if (mode == ScanOperationalMode.DATASET_LAB && (!canUseDatasetLab() || admissionCoordinator.lifecycleState() != CameraScanLifecycleState.IDLE)) return
        _uiState.update { it.copy(operationalMode = mode) }
    }
    fun setLabSubMode(subMode: DatasetLabSubMode) { if (canUseDatasetLab()) _uiState.update { it.copy(labSubMode = subMode) } }
    fun checkModelAvailability(): Boolean {
        val loaded = detector.isModelLoaded()
        _uiState.update { it.copy(cameraState = it.cameraState.copy(statusMessage = if (loaded) "Detection model loaded successfully." else "Detection model loading failed. Cannot start live scan.")) }
        return loaded
    }

    fun registerVehicle(regNumber: String) {
        val cleaned = regNumber.trim().uppercase()
        if (cleaned.isNotBlank()) _uiState.update { cur -> cur.copy(vehicleRegistration = cleaned, registeredVehicles = (cur.registeredVehicles + cleaned).distinct(), cameraState = cur.cameraState.copy(statusMessage = "Active vehicle: $cleaned. Ready to scan.")) }
    }

    fun startCameraScan(vehicleLabel: String? = null, startLocation: String? = null, routeLabel: String? = null, operatorLabel: String? = null) {
        val capturedGen = generationCoordinator.ensureCurrentGeneration()
        val launch = synchronized(scanLifecycleLock) {
            val tr = when (val admission = admissionCoordinator.tryBeginAttempt(attachedSessionManager)) {
                is AttemptAdmissionResult.Admitted -> admission.tracker
                AttemptAdmissionResult.RejectedDuplicateOrCleared -> return
                AttemptAdmissionResult.RejectedModeTransition -> { _uiState.update { it.copy(cameraState = it.cameraState.copy(isScanning = false, isPaused = false, statusMessage = "Cannot start scan while switching data mode.")) }; return }
            }
            val tok = tr.attemptToken; val veh = (vehicleLabel?.trim()?.uppercase() ?: _uiState.value.vehicleRegistration).ifBlank { "KA-01-AB-1234" }
            val loc = startLocation?.trim()?.ifBlank { "Depot" } ?: "Depot"; val route = routeLabel?.trim()?.ifBlank { loc } ?: loc
            currentSessionToken = tok; isStoppingOrStopped = false; telemetryTracker.reset()
            StartScanLaunch(tr, tok, veh, loc, route, operatorLabel?.trim()?.ifBlank { null })
        }
        persistenceQueue.enqueueStart(launch.vehicle, launch.route, launch.startLoc, launch.operator, launch.token) { res ->
            res.onSuccess { sid ->
                if (generationCoordinator.ensureCurrentGeneration() == capturedGen && launch.token == currentSessionToken && !isStoppingOrStopped) {
                    evidenceCoordinator.reset(sid); applyCameraStartSuccess(_uiState, sid, launch)
                }
            }.onFailure { err ->
                admissionCoordinator.drainAttempt(launch.tracker, persistenceQueue)
                if (generationCoordinator.ensureCurrentGeneration() == capturedGen && launch.token == currentSessionToken && !isStoppingOrStopped) {
                    isStoppingOrStopped = true
                    _uiState.update { it.copy(cameraState = it.cameraState.copy(isScanning = false, isPaused = false, activeSessionId = null, statusMessage = "Failed to start scan: ${err.localizedMessage ?: "Storage error"}")) }
                }
            }
        }
    }

    fun pauseCameraScan(): Job {
        generationCoordinator.ensureCurrentGeneration()
        if (isStoppingOrStopped || !_uiState.value.cameraState.isScanning) return CompletableDeferred(Unit)
        telemetryTracker.onPause(); val snap = telemetryTracker.snapshot()
        _uiState.update { it.copy(cameraState = it.cameraState.copy(isPaused = true, statusMessage = "Scan paused. Camera feed idle.")) }
        return persistenceQueue.enqueuePause(currentSessionToken, snap)
    }
    fun resumeCameraScan(): Job {
        generationCoordinator.ensureCurrentGeneration()
        if (isStoppingOrStopped || !_uiState.value.cameraState.isScanning) return CompletableDeferred(Unit)
        telemetryTracker.onResume(); val veh = _uiState.value.vehicleRegistration
        _uiState.update { it.copy(cameraState = it.cameraState.copy(isPaused = false, statusMessage = "Scanning as $veh (1 FPS). Monitoring road.")) }
        return persistenceQueue.enqueueResume(currentSessionToken)
    }

    fun stopCameraScan(stopLocation: String? = null) {
        generationCoordinator.ensureCurrentGeneration()
        val (token, tracker, dest, t) = synchronized(scanLifecycleLock) {
            if (isStoppingOrStopped) return; isStoppingOrStopped = true
            val tok = currentSessionToken; val tr = admissionCoordinator.currentTrackerFor(tok); val cur = _uiState.value.cameraState
            val d = stopLocation?.trim()?.ifBlank { "Destination" } ?: "Destination"; val snap = telemetryTracker.snapshot()
            val summary = buildSessionSummary(cur, _uiState.value.vehicleRegistration, d, snap)
            telemetryTracker.reset(); evidenceCoordinator.reset(null)
            _uiState.update { it.copy(cameraState = cur.copy(isScanning = false, isPaused = false, activeSessionId = null, stopLocation = d, completedSummary = summary, statusMessage = "Scan session completed at $d.")) }
            StopScanLaunch(tok, tr, d, snap)
        }
        persistenceQueue.enqueueStop(token, t, dest)
        if (tracker != null) admissionCoordinator.drainAttempt(tracker, persistenceQueue)
    }
    internal suspend fun stopActiveScanAndAwaitDrain(expectedGenerationId: Long? = null, timeoutMs: Long = DemoSessionManager.DEFAULT_DRAIN_TIMEOUT_MS): ScanDrainResult =
        stopAndAwaitCameraScanDrain(generationCoordinator, admissionCoordinator, expectedGenerationId, timeoutMs) { stopRequestOverrideForTesting?.invoke() ?: stopCameraScan(null) }
    internal suspend fun awaitActiveScanDrain(expectedGenerationId: Long? = null, timeoutMs: Long = DemoSessionManager.DEFAULT_DRAIN_TIMEOUT_MS): ScanDrainResult =
        admissionCoordinator.awaitAllDrained(expectedGenerationId, timeoutMs)?.let { ScanDrainResult.Drained(it) } ?: ScanDrainResult.DrainTimedOut("Timed out waiting for the active Demo scan to finish saving.")
    fun dismissCompletionSummary() = _uiState.update { it.copy(cameraState = it.cameraState.copy(completedSummary = null)) }
    fun recordLiveLocation(lat: Double?, lon: Double?, accuracy: Float?, gpsTimestampMs: Long?, referenceTimestampMs: Long = System.currentTimeMillis(), gpsElapsedRealtimeNanos: Long? = null, referenceElapsedRealtimeNanos: Long? = null) {
        generationCoordinator.ensureCurrentGeneration(); val cam = _uiState.value.cameraState
        if (!isStoppingOrStopped && !cam.isPaused && cam.isScanning && telemetryTracker.recordGpsSample(lat, lon, accuracy, gpsTimestampMs, referenceTimestampMs, gpsElapsedRealtimeNanos, referenceElapsedRealtimeNanos)) {
            val snap = telemetryTracker.snapshot(); _uiState.update { it.copy(cameraState = it.cameraState.copy(distanceM = snap.distanceM, validGpsFixCount = snap.validGpsFixCount)) }
        }
    }

    fun processCameraFrame(detections: List<RoadDetection>, timestampMs: Long, lat: Double? = null, lon: Double? = null, accuracy: Float? = null, frameBitmap: Bitmap? = null, gpsTimestampMs: Long? = null, gpsSnapshot: FrameGpsSnapshot? = null) {
        generationCoordinator.ensureCurrentGeneration(); val recycled = AtomicBoolean(false)
        fun recycleOnce() { if (frameBitmap != null && recycled.compareAndSet(false, true) && !frameBitmap.isRecycled) frameBitmap.recycle() }
        val cam = _uiState.value.cameraState; if (isStoppingOrStopped || cam.isPaused || !cam.isScanning) { recycleOnce(); return }
        val sid = cam.activeSessionId ?: "local"; val frameTs = gpsSnapshot?.frameEntryTimestampMs ?: timestampMs
        val effLat = gpsSnapshot?.latitude ?: lat; val effLon = gpsSnapshot?.longitude ?: lon; val effAcc = gpsSnapshot?.accuracyM ?: accuracy; val effGpsTs = gpsSnapshot?.gpsTimestampMs ?: gpsTimestampMs
        if (gpsSnapshot == null || gpsSnapshot.isValidGps) telemetryTracker.recordGpsSample(effLat, effLon, effAcc, effGpsTs, frameTs, gpsSnapshot?.gpsElapsedRealtimeNanos, gpsSnapshot?.frameEntryElapsedRealtimeNanos)
        val telemetry = telemetryTracker.recordAnalyzedFrame()
        if (cam.activeSessionId != null && telemetry.totalAnalyzedFrames % 5 == 0) persistenceQueue.enqueueTelemetry(currentSessionToken, telemetry)
        val accepted = evidenceCoordinator.filterAccepted(sid, detections, frameTs)
        val tracker = if (accepted.isEmpty()) null else admissionCoordinator.currentTrackerFor(currentSessionToken)
        if (accepted.isEmpty() || tracker == null || !admissionCoordinator.launchEvidence(tracker, ::recycleOnce) {
                if (evidenceCoordinator.persistAcceptedEvidence(sid, accepted, frameTs, effLat, effLon, effAcc, frameBitmap, effGpsTs, gpsSnapshot) { recycleOnce() } == EvidencePersistOutcome.FAILED_PERSISTENCE) tracker.recordPersistenceFailure()
            }) recycleOnce()
        applyCameraFrameUiUpdate(_uiState, detections, accepted, telemetry)
    }

    fun analyzeImage(bitmap: Bitmap?) {
        val capturedGen = generationCoordinator.ensureCurrentGeneration(); if (!canUseDatasetLab()) return
        val requestId = activeImageRequestId.incrementAndGet()
        if (bitmap == null) { _uiState.update { it.copy(imageState = ImageScanUiState(statusMessage = "Could not open the selected image.")) }; return }
        _uiState.update { it.copy(imageState = ImageScanUiState(selectedBitmap = bitmap, isScanning = true, statusMessage = "Detecting road damage in image...")) }
        launchGenerationGuardedImageAnalysis(viewModelScope, detector, bitmap, capturedGen, requestId, activeImageRequestId, generationCoordinator, _uiState)
    }

    fun selectVideo(uri: Uri?) { if (canUseDatasetLab()) _uiState.update { it.copy(videoState = VideoScanUiState(selectedVideoUri = uri, isPlaying = uri != null, statusMessage = if (uri != null) "Video playback active." else "No video selected.")) } }
    fun toggleVideoPlay() { if (canUseDatasetLab()) _uiState.update { it.copy(videoState = it.videoState.copy(isPlaying = !it.videoState.isPlaying)) } }
    fun seekVideo(targetMs: Long) { if (canUseDatasetLab()) _uiState.update { it.copy(videoState = it.videoState.copy(currentPositionMs = targetMs, seekToTargetMs = targetMs)) } }
    fun stepVideo(deltaMs: Long) { if (canUseDatasetLab()) seekVideo((_uiState.value.videoState.currentPositionMs + deltaMs).coerceIn(0L, _uiState.value.videoState.durationMs)) }
    fun resetVideo() { if (canUseDatasetLab()) _uiState.update { it.copy(videoState = it.videoState.copy(currentPositionMs = 0L, seekToTargetMs = 0L, defectTimeline = emptyList(), liveDetections = emptyList(), cumulativePotholes = 0, cumulativeCracks = 0, totalFramesScanned = 0)) } }
    fun updatePlaybackPosition(isPlaying: Boolean, currentMs: Long, durationMs: Long) { if (canUseDatasetLab()) _uiState.update { it.copy(videoState = it.videoState.copy(isPlaying = isPlaying, currentPositionMs = currentMs, durationMs = durationMs)) } }
    fun processAnalyzedFrame(detections: List<RoadDetection>, frameTimeMs: Long) {
        if (canUseDatasetLab()) _uiState.update { it.copy(videoState = VideoDefectTimelineHelper.applyAnalyzedFrame(it.videoState, detections, frameTimeMs)) }
    }
    override fun onCleared() { isStoppingOrStopped = true; admissionCoordinator.onCleared(persistenceQueue); super.onCleared() }
    companion object {
        @VisibleForTesting(otherwise = VisibleForTesting.NONE)
        internal fun createForDatasetLabTesting(
            detector: RoadDefectDetector, repository: RoadInspectionDataSource? = null, evidenceStorage: EvidenceStorage? = null,
            persistenceScope: CoroutineScope? = null, sessionManager: DemoSessionManager? = null, evidenceScope: CoroutineScope? = null, allowDatasetLabWithoutSessionManager: Boolean = true,
        ): ScanViewModel = ScanViewModel(detector, repository, evidenceStorage, persistenceScope, sessionManager, evidenceScope, allowDatasetLabWithoutSessionManager)
    }
}
