package com.roadlens.app.ui.components

import android.graphics.Bitmap
import android.os.SystemClock
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.VisibleForTesting
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.roadlens.app.ai.RoadDefectDetector
import com.roadlens.app.data.location.LocationTracker
import com.roadlens.app.domain.model.FrameGpsSnapshot
import com.roadlens.app.domain.model.RoadDetection
import com.roadlens.app.domain.util.GeoDistanceHelper
import com.roadlens.app.domain.util.GpsFixStatus
import com.roadlens.app.domain.util.GpsQualityHelper
import com.roadlens.app.domain.util.PermissionHelper
import com.roadlens.app.ui.viewmodel.CameraScanUiState
import com.roadlens.app.ui.viewmodel.ScanViewModel

/**
 * Live CameraX scan UI section with pre-scan readiness dashboard, active scanner view,
 * live telemetry controls, and post-scan completion summary.
 * Strictly under 200 lines per project engineering rules.
 */
@Composable
fun CameraScanSection(cameraState: CameraScanUiState, viewModel: ScanViewModel, detector: RoadDefectDetector, onNavigateToReport: () -> Unit = {}) =
    CameraScanSectionContent(cameraState, viewModel, detector, onNavigateToReport, scannerContent = null)

@VisibleForTesting(otherwise = VisibleForTesting.NONE)
@Composable
internal fun CameraScanSection(
    cameraState: CameraScanUiState, viewModel: ScanViewModel, detector: RoadDefectDetector,
    scannerContent: @Composable (RoadDefectDetector, Boolean, (List<RoadDetection>, Long) -> Unit) -> Unit,
    onNavigateToReport: () -> Unit = {}
) = CameraScanSectionContent(cameraState, viewModel, detector, onNavigateToReport, scannerContent = scannerContent)

@Composable
private fun CameraScanSectionContent(
    cameraState: CameraScanUiState,
    viewModel: ScanViewModel,
    detector: RoadDefectDetector,
    onNavigateToReport: () -> Unit,
    scannerContent: (@Composable (RoadDefectDetector, Boolean, (List<RoadDetection>, Long) -> Unit) -> Unit)?
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val locationTracker = remember { LocationTracker(context) }
    val location by locationTracker.currentLocation.collectAsState()

    var hasPermissions by remember { mutableStateOf(PermissionHelper.hasAllScanPermissions(context)) }
    var isSettingsMode by remember { mutableStateOf(false) }
    var showPermissionDialog by remember { mutableStateOf(false) }
    var showStartDialog by remember { mutableStateOf(false) }
    var showStopDialog by remember { mutableStateOf(false) }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) hasPermissions = PermissionHelper.hasAllScanPermissions(context)
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    DisposableEffect(hasPermissions) {
        if (hasPermissions) locationTracker.startTracking() else locationTracker.stopTracking()
        onDispose { locationTracker.stopTracking() }
    }

    LaunchedEffect(location, cameraState.isScanning, cameraState.isPaused) {
        val loc = location ?: return@LaunchedEffect
        if (cameraState.isScanning && !cameraState.isPaused) {
            viewModel.recordLiveLocation(
                loc.latitude, loc.longitude, if (loc.hasAccuracy()) loc.accuracy else null, loc.time,
                gpsElapsedRealtimeNanos = loc.elapsedRealtimeNanos,
                referenceElapsedRealtimeNanos = SystemClock.elapsedRealtimeNanos()
            )
        }
    }

    val permissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        hasPermissions = PermissionHelper.hasAllScanPermissions(context)
        if (!hasPermissions) { isSettingsMode = true; showPermissionDialog = true }
    }

    if (showPermissionDialog) {
        PermissionRequiredDialog(
            isSettingsMode = isSettingsMode,
            onDismiss = { showPermissionDialog = false },
            onRequestPermissions = { permissionLauncher.launch(PermissionHelper.REQUIRED_SCAN_PERMISSIONS) },
            onOpenSettings = { PermissionHelper.openAppSettings(context) }
        )
    }

    if (showStartDialog) {
        val currentVehicle = viewModel.uiState.collectAsState().value.vehicleRegistration
        StartScanDialog(
            initialVehicle = currentVehicle,
            onDismiss = { showStartDialog = false },
            onConfirm = { v, l -> viewModel.startCameraScan(v, l); showStartDialog = false },
            onConfirmDetails = { v, l, r, op -> viewModel.startCameraScan(v, l, r, op); showStartDialog = false }
        )
    }

    if (showStopDialog) {
        StopScanDialog(
            totalDetections = cameraState.totalDetectionsInSession,
            onDismiss = { showStopDialog = false },
            onConfirm = { l -> viewModel.stopCameraScan(l); showStopDialog = false }
        )
    }

    cameraState.completedSummary?.let { summary ->
        ScanCompletionDialog(summary = summary, onViewReport = { viewModel.dismissCompletionSummary(); onNavigateToReport() }, onDismiss = { viewModel.dismissCompletionSummary() })
    }

    val (brandNavy, amberPause, dangerRed) = Triple(Color(0xFF0B1F3A), Color(0xFFF59E0B), Color(0xFFDC2626))

    if (!cameraState.isScanning) {
        PreScanDashboard(
            isModelLoaded = detector.isModelLoaded(), lastSession = cameraState.recentSessions.firstOrNull(),
            lastSessionHazards = cameraState.lastSessionHazards, lastSessionPotholes = cameraState.lastSessionPotholes,
            lastSessionCracks = cameraState.lastSessionCracks, onViewReport = onNavigateToReport,
            onStartScan = {
                if (!PermissionHelper.hasAllScanPermissions(context)) { isSettingsMode = false; showPermissionDialog = true }
                else if (viewModel.checkModelAvailability()) showStartDialog = true
            }
        )
    } else {
        if (scannerContent == null) {
            CameraXLiveScannerView(
                detector = detector, isScanningActive = !cameraState.isPaused,
                locationProvider = { locationTracker.currentLocation.value },
                onFrameCaptured = { dets, time, frameBmp: Bitmap?, gpsSnapshot: FrameGpsSnapshot? ->
                    viewModel.processCameraFrame(dets, time, frameBitmap = frameBmp, gpsSnapshot = gpsSnapshot)
                }
            )
        } else {
            scannerContent(detector, !cameraState.isPaused) { dets, time -> viewModel.processCameraFrame(dets, time) }
        }

        Spacer(Modifier.height(10.dp))
        val (gpsStatus, gpsLabel) = GpsQualityHelper.formatStatusLabel(location, System.currentTimeMillis(), SystemClock.elapsedRealtimeNanos())
        val gpsColor = when (gpsStatus) {
            GpsFixStatus.ACQUIRING -> Color(0xFF6B7280)
            GpsFixStatus.LOCKED -> Color(0xFF16A34A)
            GpsFixStatus.STALE, GpsFixStatus.WEAK -> Color(0xFFD97706)
        }
        Surface(color = Color.White, shape = RoundedCornerShape(8.dp), modifier = Modifier.fillMaxWidth()) {
            Row(modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.weight(1f)) {
                    Surface(color = gpsColor, shape = RoundedCornerShape(4.dp), modifier = Modifier.size(8.dp)) {}
                    Spacer(Modifier.width(8.dp))
                    Text(gpsLabel, fontSize = 11.sp, fontWeight = FontWeight.SemiBold, color = gpsColor)
                }
                Text("${GeoDistanceHelper.formatDistance(cameraState.distanceM)} • ${cameraState.totalAnalyzedFrames}f", fontSize = 11.sp, fontWeight = FontWeight.Bold, color = brandNavy)
            }
        }

        Spacer(Modifier.height(10.dp))
        StatusCard(status = cameraState.statusMessage, isLoading = !cameraState.isPaused)

        Spacer(Modifier.height(12.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
            Button(
                onClick = { if (cameraState.isPaused) viewModel.resumeCameraScan() else viewModel.pauseCameraScan() },
                modifier = Modifier.weight(1f), shape = RoundedCornerShape(12.dp),
                colors = ButtonDefaults.buttonColors(containerColor = if (cameraState.isPaused) brandNavy else amberPause)
            ) { Text(if (cameraState.isPaused) "Resume Scan" else "Pause Scan", color = Color.White, fontWeight = FontWeight.SemiBold) }
            Button(
                onClick = { showStopDialog = true }, modifier = Modifier.weight(1f), shape = RoundedCornerShape(12.dp),
                colors = ButtonDefaults.buttonColors(containerColor = dangerRed)
            ) { Text("Stop Scan", color = Color.White, fontWeight = FontWeight.SemiBold) }
        }

        Spacer(Modifier.height(12.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp), modifier = Modifier.fillMaxWidth()) {
            OverviewCard("Potholes", cameraState.potholesInSession.toString(), "!", Color(0xFFC46B54), Modifier.weight(1f))
            OverviewCard("Cracks", cameraState.cracksInSession.toString(), "⌖", Color(0xFFB17A35), Modifier.weight(1f))
        }

        if (cameraState.liveDetections.isNotEmpty()) {
            Spacer(Modifier.height(14.dp))
            DetectionsListSection(detections = cameraState.liveDetections)
        }
    }
}
