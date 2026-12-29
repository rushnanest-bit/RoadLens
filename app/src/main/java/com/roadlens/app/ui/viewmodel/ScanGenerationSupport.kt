package com.roadlens.app.ui.viewmodel

import android.graphics.Bitmap
import com.roadlens.app.ai.RoadDefectDetector
import com.roadlens.app.data.mode.DemoSessionManager
import com.roadlens.app.data.repository.RoadInspectionDataSource
import com.roadlens.app.domain.model.DatasetLabSubMode
import com.roadlens.app.domain.model.RoadDetection
import com.roadlens.app.domain.model.ScanOperationalMode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicLong

/**
 * Coordinates synchronous generation tracking, Dataset Lab mode gating, and transient state resets
 * across [ScanViewModel] LIVE/DEMO transitions.
 */
internal class ScanGenerationCoordinator(
    private val sessionManager: DemoSessionManager?,
    private val allowDatasetLabWithoutSessionManager: Boolean,
    private val onResetGeneration: (Long) -> Unit,
) {
    private val lock = Any()
    private var trackedGenerationId: Long = ViewModelGenerationHelper.currentGenerationId(sessionManager)

    fun ensureCurrentGeneration(): Long =
        ensureGeneration(ViewModelGenerationHelper.currentGenerationId(sessionManager))

    fun ensureGeneration(targetGenId: Long): Long = synchronized(lock) {
        if (targetGenId > trackedGenerationId) {
            trackedGenerationId = targetGenId
            onResetGeneration(targetGenId)
        }
        trackedGenerationId
    }

    fun canUseDatasetLab(): Boolean {
        ensureCurrentGeneration()
        return if (sessionManager != null) sessionManager.currentContext.isDemo else allowDatasetLabWithoutSessionManager
    }
}

internal fun ScanScreenUiState.resetForGenerationChange(): ScanScreenUiState = ScanScreenUiState(
    operationalMode = ScanOperationalMode.LIVE_SCAN,
    labSubMode = DatasetLabSubMode.IMAGE,
    vehicleRegistration = vehicleRegistration,
    registeredVehicles = registeredVehicles,
    cameraState = CameraScanUiState(),
    imageState = ImageScanUiState(),
    videoState = VideoScanUiState(),
    metricsState = OverviewMetricsUiState()
)

internal fun launchScanRepositoryFlows(
    scope: CoroutineScope,
    repository: RoadInspectionDataSource?,
    sessionManager: DemoSessionManager?,
    generationCoordinator: ScanGenerationCoordinator,
    uiState: MutableStateFlow<ScanScreenUiState>,
) {
    sessionManager?.let { mgr ->
        scope.launch { mgr.modeContext.collect { generationCoordinator.ensureGeneration(it.generationId) } }
    }
    repository ?: return
    scope.launch {
        ViewModelGenerationHelper.generationScopedFlow(sessionManager, generationCoordinator::ensureGeneration) {
            combine(repository.totalSessions, repository.totalHazards, repository.totalPotholes, repository.pendingReviews, ::OverviewMetricsUiState)
        }.collect { (gen, metrics) ->
            if (generationCoordinator.ensureCurrentGeneration() == gen) uiState.update { it.copy(metricsState = metrics) }
        }
    }
    scope.launch {
        ViewModelGenerationHelper.generationScopedFlow(sessionManager, generationCoordinator::ensureGeneration) {
            combine(repository.getAllSessions(), repository.getAllEvents(), ::computeRecentSessionSummary)
        }.collect { (gen, pair) ->
            if (generationCoordinator.ensureCurrentGeneration() == gen) {
                val (list, stats) = pair
                uiState.update {
                    it.copy(cameraState = it.cameraState.copy(recentSessions = list, lastSessionHazards = stats.first, lastSessionPotholes = stats.second, lastSessionCracks = stats.third))
                }
            }
        }
    }
}

internal suspend fun stopAndAwaitCameraScanDrain(
    generationCoordinator: ScanGenerationCoordinator,
    admissionCoordinator: ScanAdmissionCoordinator,
    expectedGenerationId: Long?,
    timeoutMs: Long,
    performStop: () -> Unit,
): ScanDrainResult {
    val capturedGen = generationCoordinator.ensureCurrentGeneration()
    if (expectedGenerationId != null && capturedGen != expectedGenerationId) {
        return ScanDrainResult.Drained(DrainAggregateSnapshot(expectedGenerationId, false, 0))
    }
    if (admissionCoordinator.lifecycleState() == CameraScanLifecycleState.ACTIVE_SCANNING) {
        try {
            performStop()
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            return ScanDrainResult.StopRequestFailed(t.message ?: "Could not stop the active scan cleanly.")
        }
        if (admissionCoordinator.lifecycleState() == CameraScanLifecycleState.ACTIVE_SCANNING) {
            return ScanDrainResult.StopRequestFailed("Could not stop the active scan cleanly.")
        }
    }
    val snap = admissionCoordinator.awaitAllDrained(expectedGenerationId ?: capturedGen, timeoutMs)
        ?: return ScanDrainResult.DrainTimedOut("Timed out waiting for the active Demo scan to finish saving.")
    return ScanDrainResult.Drained(snap)
}

internal fun launchGenerationGuardedImageAnalysis(
    scope: CoroutineScope,
    detector: RoadDefectDetector,
    bitmap: Bitmap,
    capturedGen: Long,
    requestId: Long,
    activeImageRequestId: AtomicLong,
    generationCoordinator: ScanGenerationCoordinator,
    uiState: MutableStateFlow<ScanScreenUiState>,
) {
    scope.launch {
        try {
            val res = withContext(Dispatchers.Default) { detector.detect(bitmap) }
            if (generationCoordinator.ensureCurrentGeneration() != capturedGen || activeImageRequestId.get() != requestId || !generationCoordinator.canUseDatasetLab()) return@launch
            val msg = if (res.detections.isEmpty()) "Scan completed. No road defects detected." else "Scan completed. ${res.detections.size} defect(s) detected."
            uiState.update { it.copy(imageState = it.imageState.copy(detectionResult = res, statusMessage = msg, isScanning = false)) }
        } catch (e: Exception) {
            if (generationCoordinator.ensureCurrentGeneration() != capturedGen || activeImageRequestId.get() != requestId || !generationCoordinator.canUseDatasetLab()) return@launch
            uiState.update { it.copy(imageState = it.imageState.copy(isScanning = false, statusMessage = "Detection failed: ${e.localizedMessage ?: "Unknown error"}")) }
        }
    }
}

internal data class StartScanLaunch(val tracker: ScanAdmissionTracker, val token: Long, val vehicle: String, val startLoc: String, val route: String, val operator: String?)
internal data class StopScanLaunch(val token: Long, val tracker: ScanAdmissionTracker?, val dest: String, val telemetry: SessionTelemetrySnapshot)

internal fun applyCameraStartSuccess(
    uiState: MutableStateFlow<ScanScreenUiState>,
    sid: String,
    launch: StartScanLaunch,
) {
    uiState.update { cur ->
        cur.copy(
            vehicleRegistration = launch.vehicle,
            registeredVehicles = (cur.registeredVehicles + launch.vehicle).distinct(),
            cameraState = cur.cameraState.copy(
                isScanning = true, isPaused = false, activeSessionId = sid, startLocation = launch.startLoc,
                routeLabel = launch.route, operatorLabel = launch.operator, distanceM = 0f, validGpsFixCount = 0,
                totalAnalyzedFrames = 0, liveDetections = emptyList(), totalDetectionsInSession = 0,
                potholesInSession = 0, cracksInSession = 0, completedSummary = null,
                statusMessage = "Scanning as ${launch.vehicle} from ${launch.startLoc} (1 FPS). Monitoring road."
            )
        )
    }
}

internal fun applyCameraFrameUiUpdate(
    uiState: MutableStateFlow<ScanScreenUiState>,
    detections: List<RoadDetection>,
    accepted: List<RoadDetection>,
    telemetry: SessionTelemetrySnapshot,
) {
    val potholes = accepted.count { it.classIndex == 3 }
    val status = when {
        detections.isEmpty() -> "Live: Road surface clear."
        accepted.isEmpty() -> "Live: Tracking ${detections.size} defect(s)."
        else -> "Live: Detected ${accepted.size} new defect(s)."
    }
    uiState.update { cur ->
        cur.copy(
            cameraState = cur.cameraState.copy(
                liveDetections = detections, statusMessage = status,
                distanceM = telemetry.distanceM, validGpsFixCount = telemetry.validGpsFixCount, totalAnalyzedFrames = telemetry.totalAnalyzedFrames,
                totalDetectionsInSession = cur.cameraState.totalDetectionsInSession + accepted.size,
                potholesInSession = cur.cameraState.potholesInSession + potholes,
                cracksInSession = cur.cameraState.cracksInSession + (accepted.size - potholes)
            )
        )
    }
}
