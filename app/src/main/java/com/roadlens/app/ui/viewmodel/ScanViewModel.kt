package com.roadlens.app.ui.viewmodel

import android.graphics.Bitmap
import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.roadlens.app.ai.RoadDefectDetector
import com.roadlens.app.data.repository.RoadInspectionRepository
import com.roadlens.app.data.storage.EvidenceStorage
import com.roadlens.app.domain.model.DatasetLabSubMode
import com.roadlens.app.domain.model.RoadDetection
import com.roadlens.app.domain.model.ScanOperationalMode
import com.roadlens.app.domain.model.VideoDefectRecord
import com.roadlens.app.domain.util.GeometryUtils
import com.roadlens.app.domain.util.TimeFormatter
import com.roadlens.app.domain.util.effectiveClassId
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs

/**
 * ViewModel managing RoadLens scanning workflows, deduplicated live evidence capture, and persistence.
 * Maintained strictly under 200 lines per project engineering rules.
 */
class ScanViewModel(
    private val detector: RoadDefectDetector,
    private val repository: RoadInspectionRepository? = null,
    evidenceStorage: EvidenceStorage? = null
) : ViewModel() {

    private val _uiState = MutableStateFlow(ScanScreenUiState())
    val uiState: StateFlow<ScanScreenUiState> = _uiState.asStateFlow()
    private val evidenceCoordinator = LiveEvidenceCoordinator(repository, evidenceStorage)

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
                    val p = lastEvs.count { it.effectiveClassId == 3 }
                    val c = lastEvs.count { it.effectiveClassId in listOf(0, 1, 2) }
                    list to Triple(lastEvs.size, p, c)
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

    fun startCameraScan(vehicleLabel: String? = null, startLocation: String? = null) {
        val activeVehicle = (vehicleLabel?.trim()?.uppercase() ?: _uiState.value.vehicleRegistration).ifBlank { "KA-01-AB-1234" }
        val startLoc = startLocation?.trim()?.ifBlank { "Depot" } ?: "Depot"
        viewModelScope.launch {
            val sid = repository?.startSession(activeVehicle, startLoc, "CAMERA", startLoc) ?: "camera-session"
            evidenceCoordinator.reset(sid)
            _uiState.update { cur ->
                cur.copy(vehicleRegistration = activeVehicle, registeredVehicles = (cur.registeredVehicles + activeVehicle).distinct(),
                    cameraState = cur.cameraState.copy(
                        isScanning = true, isPaused = false, activeSessionId = sid, startLocation = startLoc,
                        liveDetections = emptyList(), totalDetectionsInSession = 0, potholesInSession = 0, cracksInSession = 0,
                        completedSummary = null, statusMessage = "Scanning as $activeVehicle from $startLoc (1 FPS). Monitoring road."
                    )
                )
            }
        }
    }

    fun pauseCameraScan() = viewModelScope.launch {
        _uiState.value.cameraState.activeSessionId?.let { repository?.updateSessionStatus(it, "PAUSED") }
        _uiState.update { it.copy(cameraState = it.cameraState.copy(isPaused = true, statusMessage = "Scan paused. Camera feed idle.")) }
    }

    fun resumeCameraScan() = viewModelScope.launch {
        val veh = _uiState.value.vehicleRegistration
        _uiState.value.cameraState.activeSessionId?.let { repository?.updateSessionStatus(it, "ACTIVE") }
        _uiState.update { it.copy(cameraState = it.cameraState.copy(isPaused = false, statusMessage = "Scanning as $veh (1 FPS). Monitoring road.")) }
    }

    fun stopCameraScan(stopLocation: String? = null) {
        val cur = _uiState.value.cameraState
        val sid = cur.activeSessionId ?: "local"
        val startLoc = cur.startLocation ?: "Start Depot"
        val dest = stopLocation?.trim()?.ifBlank { "Destination" } ?: "Destination"
        val summary = SessionSummaryData(sid, _uiState.value.vehicleRegistration, startLoc, dest, cur.totalDetectionsInSession, cur.potholesInSession, cur.cracksInSession)
        evidenceCoordinator.reset(null)
        viewModelScope.launch {
            if (cur.activeSessionId != null) repository?.finishSession(cur.activeSessionId, dest)
            _uiState.update { it.copy(cameraState = it.cameraState.copy(isScanning = false, isPaused = false, activeSessionId = null, stopLocation = dest, completedSummary = summary, statusMessage = "Scan session completed at $dest.")) }
        }
    }

    fun dismissCompletionSummary() = _uiState.update { it.copy(cameraState = it.cameraState.copy(completedSummary = null)) }

    fun processCameraFrame(detections: List<RoadDetection>, timestampMs: Long, lat: Double? = null, lon: Double? = null, accuracy: Float? = null, frameBitmap: Bitmap? = null, gpsTimestampMs: Long? = null) {
        val recycled = AtomicBoolean(false)
        fun recycleOnce() {
            if (frameBitmap != null && recycled.compareAndSet(false, true) && !frameBitmap.isRecycled) frameBitmap.recycle()
        }
        val cam = _uiState.value.cameraState
        if (cam.isPaused || !cam.isScanning) { recycleOnce(); return }
        val sid = cam.activeSessionId ?: "local"
        val accepted = evidenceCoordinator.filterAccepted(sid, detections, timestampMs)
        if (accepted.isEmpty()) {
            recycleOnce()
        } else {
            viewModelScope.launch {
                evidenceCoordinator.persistAcceptedEvidence(sid, accepted, timestampMs, lat, lon, accuracy, frameBitmap, gpsTimestampMs) { recycleOnce() }
            }
        }
        val p = accepted.count { it.classIndex == 3 }
        val status = when {
            detections.isEmpty() -> "Live: Road surface clear."
            accepted.isEmpty() -> "Live: Tracking ${detections.size} defect(s)."
            else -> "Live: Detected ${accepted.size} new defect(s)."
        }
        _uiState.update { cur ->
            cur.copy(cameraState = cur.cameraState.copy(
                liveDetections = detections, statusMessage = status,
                totalDetectionsInSession = cur.cameraState.totalDetectionsInSession + accepted.size,
                potholesInSession = cur.cameraState.potholesInSession + p, cracksInSession = cur.cameraState.cracksInSession + (accepted.size - p)
            ))
        }
    }

    fun analyzeImage(bitmap: Bitmap?) {
        if (bitmap == null) return _uiState.update { it.copy(imageState = ImageScanUiState(statusMessage = "Could not open the selected image.")) }
        _uiState.update { it.copy(imageState = ImageScanUiState(selectedBitmap = bitmap, isScanning = true, statusMessage = "Detecting road damage in image...")) }
        viewModelScope.launch {
            try {
                val result = withContext(Dispatchers.Default) { detector.detect(bitmap) }
                val msg = if (result.detections.isEmpty()) "Scan completed. No road defects detected." else "Scan completed. ${result.detections.size} defect(s) detected."
                _uiState.update { cur -> cur.copy(imageState = cur.imageState.copy(detectionResult = result, statusMessage = msg, isScanning = false)) }
            } catch (e: Exception) {
                _uiState.update { cur -> cur.copy(imageState = cur.imageState.copy(isScanning = false, statusMessage = "Detection failed: ${e.localizedMessage ?: "Unknown error"}")) }
            }
        }
    }

    fun selectVideo(uri: Uri?) = _uiState.update { cur ->
        cur.copy(videoState = VideoScanUiState(selectedVideoUri = uri, isPlaying = uri != null, statusMessage = if (uri != null) "Video playback active." else "No video selected."))
    }
    fun toggleVideoPlay() = _uiState.update { it.copy(videoState = it.videoState.copy(isPlaying = !it.videoState.isPlaying)) }
    fun seekVideo(targetMs: Long) = _uiState.update { it.copy(videoState = it.videoState.copy(currentPositionMs = targetMs, seekToTargetMs = targetMs)) }
    fun stepVideo(deltaMs: Long) = seekVideo((_uiState.value.videoState.currentPositionMs + deltaMs).coerceIn(0L, _uiState.value.videoState.durationMs))
    fun resetVideo() = _uiState.update { it.copy(videoState = it.videoState.copy(currentPositionMs = 0L, seekToTargetMs = 0L, defectTimeline = emptyList(), liveDetections = emptyList(), cumulativePotholes = 0, cumulativeCracks = 0, totalFramesScanned = 0)) }
    fun updatePlaybackPosition(isPlaying: Boolean, currentMs: Long, durationMs: Long) = _uiState.update { it.copy(videoState = it.videoState.copy(isPlaying = isPlaying, currentPositionMs = currentMs, durationMs = durationMs)) }

    fun processAnalyzedFrame(detections: List<RoadDetection>, frameTimeMs: Long) {
        val currentTimeline = _uiState.value.videoState.defectTimeline.toMutableList()
        for (det in detections) {
            val idx = currentTimeline.indexOfFirst { r ->
                r.classIndex == det.classIndex && abs(frameTimeMs - r.timestampMs) <= 1200L &&
                    (GeometryUtils.calculateIoU(det.normLeft, det.normTop, det.normRight, det.normBottom, r.normLeft, r.normTop, r.normRight, r.normBottom) > 0.15f ||
                        GeometryUtils.areCentersClose(det.normLeft, det.normTop, det.normRight, det.normBottom, r.normLeft, r.normTop, r.normRight, r.normBottom))
            }
            if (idx >= 0) {
                val existing = currentTimeline[idx]
                if (det.confidence > existing.confidence) currentTimeline[idx] = existing.copy(confidence = det.confidence, timestampMs = frameTimeMs, timeFormatted = TimeFormatter.formatMmSs(frameTimeMs))
            } else {
                currentTimeline.add(VideoDefectRecord(currentTimeline.size + 1, det.className, det.classIndex, det.confidence, frameTimeMs, TimeFormatter.formatMmSs(frameTimeMs), det.left, det.top, det.right, det.bottom, det.normLeft, det.normTop, det.normRight, det.normBottom))
            }
        }
        currentTimeline.sortBy { it.timestampMs }
        val total = currentTimeline.size
        val status = if (detections.isEmpty()) { if (total == 0) "Live: No defects currently in view." else "Live: No defects in view ($total total detected)." } else "Live: ${detections.size} defect(s) in view ($total total detected)."
        _uiState.update { cur -> cur.copy(videoState = cur.videoState.copy(liveDetections = detections, defectTimeline = currentTimeline, cumulativePotholes = currentTimeline.count { it.classIndex == 3 }, cumulativeCracks = currentTimeline.count { it.classIndex != 3 }, totalFramesScanned = cur.videoState.totalFramesScanned + 1, statusMessage = status)) }
    }
}
