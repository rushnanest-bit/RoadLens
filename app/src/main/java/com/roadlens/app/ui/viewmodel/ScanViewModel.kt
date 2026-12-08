package com.roadlens.app.ui.viewmodel

import android.graphics.Bitmap
import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.roadlens.app.ai.RoadDefectDetector
import com.roadlens.app.data.repository.RoadInspectionRepository
import com.roadlens.app.data.storage.EvidenceStorage
import com.roadlens.app.domain.model.DatasetLabSubMode
import com.roadlens.app.domain.model.FrameGpsSnapshot
import com.roadlens.app.domain.model.RoadDetection
import com.roadlens.app.domain.model.ScanOperationalMode
import com.roadlens.app.domain.util.effectiveClassId
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean

/** ViewModel managing RoadLens scanning workflows, live evidence capture, and persistence (<= 200 lines). */
class ScanViewModel(
    private val detector: RoadDefectDetector,
    repository: RoadInspectionRepository? = null,
    evidenceStorage: EvidenceStorage? = null,
    persistenceScope: CoroutineScope? = null
) : ViewModel() {

    private val _uiState = MutableStateFlow(ScanScreenUiState())
    val uiState: StateFlow<ScanScreenUiState> = _uiState.asStateFlow()
    internal val attachedDetector: RoadDefectDetector get() = detector
    private val evidenceCoordinator = LiveEvidenceCoordinator(repository, evidenceStorage)
    private val telemetryTracker = SessionTelemetryTracker()
    private val persistenceQueue = SessionPersistenceQueue(persistenceScope ?: CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate), repository, cancelScopeOnDrain = persistenceScope == null)
    private var currentSessionToken: Long = 0L
    private var isStoppingOrStopped: Boolean = true

    init {
        repository?.let { repo ->
            viewModelScope.launch {
                combine(repo.totalSessions, repo.totalHazards, repo.totalPotholes, repo.pendingReviews) { s, h, p, pr ->
                    OverviewMetricsUiState(s, h, p, pr)
                }.collect { m -> _uiState.update { it.copy(metricsState = m) } }
            }
            viewModelScope.launch {
                combine(repo.getAllSessions(), repo.getAllEvents()) { list, evts ->
                    val last = list.firstOrNull()
                    val lastEvs = if (last != null) evts.filter { it.sessionId == last.sessionId && it.reviewStatus != "DISMISSED" } else emptyList()
                    list to Triple(lastEvs.size, lastEvs.count { it.effectiveClassId == 3 }, lastEvs.count { it.effectiveClassId in listOf(0, 1, 2) })
                }.collect { (list, stats) ->
                    _uiState.update { it.copy(cameraState = it.cameraState.copy(recentSessions = list, lastSessionHazards = stats.first, lastSessionPotholes = stats.second, lastSessionCracks = stats.third)) }
                }
            }
        }
    }

    fun setOperationalMode(mode: ScanOperationalMode) = _uiState.update { it.copy(operationalMode = mode) }
    fun setLabSubMode(subMode: DatasetLabSubMode) = _uiState.update { it.copy(labSubMode = subMode) }

    fun checkModelAvailability(): Boolean {
        val loaded = detector.isModelLoaded()
        _uiState.update { it.copy(cameraState = it.cameraState.copy(statusMessage = if (loaded) "Detection model loaded successfully." else "Detection model loading failed. Cannot start live scan.")) }
        return loaded
    }

    fun registerVehicle(regNumber: String) {
        val cleaned = regNumber.trim().uppercase()
        if (cleaned.isNotBlank()) _uiState.update { cur ->
            cur.copy(vehicleRegistration = cleaned, registeredVehicles = (cur.registeredVehicles + cleaned).distinct(),
                cameraState = cur.cameraState.copy(statusMessage = "Active vehicle: $cleaned. Ready to scan."))
        }
    }

    fun startCameraScan(vehicleLabel: String? = null, startLocation: String? = null, routeLabel: String? = null, operatorLabel: String? = null) {
        val activeVehicle = (vehicleLabel?.trim()?.uppercase() ?: _uiState.value.vehicleRegistration).ifBlank { "KA-01-AB-1234" }
        val startLoc = startLocation?.trim()?.ifBlank { "Depot" } ?: "Depot"
        val cleanRoute = routeLabel?.trim()?.ifBlank { startLoc } ?: startLoc
        val cleanOperator = operatorLabel?.trim()?.ifBlank { null }
        val token = ++currentSessionToken
        isStoppingOrStopped = false
        telemetryTracker.reset()
        persistenceQueue.enqueueStart(activeVehicle, cleanRoute, startLoc, cleanOperator, token) { res ->
            res.onSuccess { sid ->
                evidenceCoordinator.reset(sid)
                if (token == currentSessionToken && !isStoppingOrStopped) _uiState.update { cur ->
                    cur.copy(vehicleRegistration = activeVehicle, registeredVehicles = (cur.registeredVehicles + activeVehicle).distinct(),
                        cameraState = cur.cameraState.copy(isScanning = true, isPaused = false, activeSessionId = sid, startLocation = startLoc, routeLabel = cleanRoute,
                            operatorLabel = cleanOperator, distanceM = 0f, validGpsFixCount = 0, totalAnalyzedFrames = 0, liveDetections = emptyList(),
                            totalDetectionsInSession = 0, potholesInSession = 0, cracksInSession = 0, completedSummary = null,
                            statusMessage = "Scanning as $activeVehicle from $startLoc (1 FPS). Monitoring road."))
                }
            }.onFailure { err ->
                if (token == currentSessionToken && !isStoppingOrStopped) {
                    isStoppingOrStopped = true
                    _uiState.update { it.copy(cameraState = it.cameraState.copy(isScanning = false, isPaused = false, activeSessionId = null, statusMessage = "Failed to start scan: ${err.localizedMessage ?: "Storage error"}")) }
                }
            }
        }
    }

    fun pauseCameraScan(): Job {
        if (isStoppingOrStopped || !_uiState.value.cameraState.isScanning) return CompletableDeferred(Unit)
        telemetryTracker.onPause()
        val snap = telemetryTracker.snapshot()
        _uiState.update { it.copy(cameraState = it.cameraState.copy(isPaused = true, statusMessage = "Scan paused. Camera feed idle.")) }
        return persistenceQueue.enqueuePause(currentSessionToken, snap)
    }

    fun resumeCameraScan(): Job {
        if (isStoppingOrStopped || !_uiState.value.cameraState.isScanning) return CompletableDeferred(Unit)
        telemetryTracker.onResume()
        val veh = _uiState.value.vehicleRegistration
        _uiState.update { it.copy(cameraState = it.cameraState.copy(isPaused = false, statusMessage = "Scanning as $veh (1 FPS). Monitoring road.")) }
        return persistenceQueue.enqueueResume(currentSessionToken)
    }

    fun stopCameraScan(stopLocation: String? = null) {
        if (isStoppingOrStopped) return
        isStoppingOrStopped = true
        val cur = _uiState.value.cameraState
        val sid = cur.activeSessionId ?: "local"
        val startLoc = cur.startLocation ?: "Start Depot"
        val dest = stopLocation?.trim()?.ifBlank { "Destination" } ?: "Destination"
        val t = telemetryTracker.snapshot()
        val summary = SessionSummaryData(sid, _uiState.value.vehicleRegistration, startLoc, dest, cur.totalDetectionsInSession, cur.potholesInSession, cur.cracksInSession, distanceM = t.distanceM, validGpsFixCount = t.validGpsFixCount, totalAnalyzedFrames = t.totalAnalyzedFrames, routeLabel = cur.routeLabel, operatorLabel = cur.operatorLabel)
        telemetryTracker.reset()
        evidenceCoordinator.reset(null)
        _uiState.update { it.copy(cameraState = it.cameraState.copy(isScanning = false, isPaused = false, activeSessionId = null, stopLocation = dest, completedSummary = summary, statusMessage = "Scan session completed at $dest.")) }
        persistenceQueue.enqueueStop(currentSessionToken, t, dest)
    }

    fun dismissCompletionSummary() = _uiState.update { it.copy(cameraState = it.cameraState.copy(completedSummary = null)) }

    fun recordLiveLocation(lat: Double?, lon: Double?, accuracy: Float?, gpsTimestampMs: Long?, referenceTimestampMs: Long = System.currentTimeMillis(), gpsElapsedRealtimeNanos: Long? = null, referenceElapsedRealtimeNanos: Long? = null) {
        val cam = _uiState.value.cameraState
        if (!isStoppingOrStopped && !cam.isPaused && cam.isScanning && telemetryTracker.recordGpsSample(lat, lon, accuracy, gpsTimestampMs, referenceTimestampMs, gpsElapsedRealtimeNanos, referenceElapsedRealtimeNanos)) {
            val snap = telemetryTracker.snapshot()
            _uiState.update { it.copy(cameraState = it.cameraState.copy(distanceM = snap.distanceM, validGpsFixCount = snap.validGpsFixCount)) }
        }
    }

    fun processCameraFrame(detections: List<RoadDetection>, timestampMs: Long, lat: Double? = null, lon: Double? = null, accuracy: Float? = null, frameBitmap: Bitmap? = null, gpsTimestampMs: Long? = null, gpsSnapshot: FrameGpsSnapshot? = null) {
        val recycled = AtomicBoolean(false)
        fun recycleOnce() { if (frameBitmap != null && recycled.compareAndSet(false, true) && !frameBitmap.isRecycled) frameBitmap.recycle() }
        val cam = _uiState.value.cameraState
        if (isStoppingOrStopped || cam.isPaused || !cam.isScanning) { recycleOnce(); return }
        val sid = cam.activeSessionId ?: "local"
        val frameTs = gpsSnapshot?.frameEntryTimestampMs ?: timestampMs
        val effLat = if (gpsSnapshot != null) gpsSnapshot.latitude else lat
        val effLon = if (gpsSnapshot != null) gpsSnapshot.longitude else lon
        val effAcc = if (gpsSnapshot != null) gpsSnapshot.accuracyM else accuracy
        val effGpsTs = if (gpsSnapshot != null) gpsSnapshot.gpsTimestampMs else gpsTimestampMs
        if (gpsSnapshot == null || gpsSnapshot.isValidGps) telemetryTracker.recordGpsSample(effLat, effLon, effAcc, effGpsTs, frameTs, gpsSnapshot?.gpsElapsedRealtimeNanos, gpsSnapshot?.frameEntryElapsedRealtimeNanos)
        val telemetry = telemetryTracker.recordAnalyzedFrame()
        if (cam.activeSessionId != null && telemetry.totalAnalyzedFrames % 5 == 0) persistenceQueue.enqueueTelemetry(currentSessionToken, telemetry)
        val accepted = evidenceCoordinator.filterAccepted(sid, detections, frameTs)
        if (accepted.isEmpty()) recycleOnce() else viewModelScope.launch { evidenceCoordinator.persistAcceptedEvidence(sid, accepted, frameTs, effLat, effLon, effAcc, frameBitmap, effGpsTs, gpsSnapshot) { recycleOnce() } }
        val p = accepted.count { it.classIndex == 3 }
        val status = if (detections.isEmpty()) "Live: Road surface clear." else if (accepted.isEmpty()) "Live: Tracking ${detections.size} defect(s)." else "Live: Detected ${accepted.size} new defect(s)."
        _uiState.update { cur -> cur.copy(cameraState = cur.cameraState.copy(liveDetections = detections, statusMessage = status, distanceM = telemetry.distanceM, validGpsFixCount = telemetry.validGpsFixCount, totalAnalyzedFrames = telemetry.totalAnalyzedFrames, totalDetectionsInSession = cur.cameraState.totalDetectionsInSession + accepted.size, potholesInSession = cur.cameraState.potholesInSession + p, cracksInSession = cur.cameraState.cracksInSession + (accepted.size - p))) }
    }

    fun analyzeImage(bitmap: Bitmap?) {
        if (bitmap == null) return _uiState.update { it.copy(imageState = ImageScanUiState(statusMessage = "Could not open the selected image.")) }
        _uiState.update { it.copy(imageState = ImageScanUiState(selectedBitmap = bitmap, isScanning = true, statusMessage = "Detecting road damage in image...")) }
        viewModelScope.launch {
            try {
                val res = withContext(Dispatchers.Default) { detector.detect(bitmap) }
                val msg = if (res.detections.isEmpty()) "Scan completed. No road defects detected." else "Scan completed. ${res.detections.size} defect(s) detected."
                _uiState.update { it.copy(imageState = it.imageState.copy(detectionResult = res, statusMessage = msg, isScanning = false)) }
            } catch (e: Exception) { _uiState.update { it.copy(imageState = it.imageState.copy(isScanning = false, statusMessage = "Detection failed: ${e.localizedMessage ?: "Unknown error"}")) } }
        }
    }

    fun selectVideo(uri: Uri?) = _uiState.update { it.copy(videoState = VideoScanUiState(selectedVideoUri = uri, isPlaying = uri != null, statusMessage = if (uri != null) "Video playback active." else "No video selected.")) }
    fun toggleVideoPlay() = _uiState.update { it.copy(videoState = it.videoState.copy(isPlaying = !it.videoState.isPlaying)) }
    fun seekVideo(targetMs: Long) = _uiState.update { it.copy(videoState = it.videoState.copy(currentPositionMs = targetMs, seekToTargetMs = targetMs)) }
    fun stepVideo(deltaMs: Long) = seekVideo((_uiState.value.videoState.currentPositionMs + deltaMs).coerceIn(0L, _uiState.value.videoState.durationMs))
    fun resetVideo() = _uiState.update { it.copy(videoState = it.videoState.copy(currentPositionMs = 0L, seekToTargetMs = 0L, defectTimeline = emptyList(), liveDetections = emptyList(), cumulativePotholes = 0, cumulativeCracks = 0, totalFramesScanned = 0)) }
    fun updatePlaybackPosition(isPlaying: Boolean, currentMs: Long, durationMs: Long) = _uiState.update { it.copy(videoState = it.videoState.copy(isPlaying = isPlaying, currentPositionMs = currentMs, durationMs = durationMs)) }

    fun processAnalyzedFrame(detections: List<RoadDetection>, frameTimeMs: Long) {
        val timeline = VideoDefectTimelineHelper.mergeFrameDetections(_uiState.value.videoState.defectTimeline, detections, frameTimeMs)
        val total = timeline.size
        val status = if (detections.isEmpty()) { if (total == 0) "Live: No defects currently in view." else "Live: No defects in view ($total total detected)." } else "Live: ${detections.size} defect(s) in view ($total total detected)."
        _uiState.update { it.copy(videoState = it.videoState.copy(liveDetections = detections, defectTimeline = timeline, cumulativePotholes = timeline.count { d -> d.classIndex == 3 }, cumulativeCracks = timeline.count { d -> d.classIndex != 3 }, totalFramesScanned = it.videoState.totalFramesScanned + 1, statusMessage = status)) }
    }

    override fun onCleared() { isStoppingOrStopped = true; persistenceQueue.close(); super.onCleared() }
}
