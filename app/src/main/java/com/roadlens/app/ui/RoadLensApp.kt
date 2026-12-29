package com.roadlens.app.ui

import android.graphics.BitmapFactory
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Scaffold
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import com.roadlens.app.ai.RoadDefectDetector
import com.roadlens.app.data.mode.ModeTransitionResult
import com.roadlens.app.domain.model.DatasetLabSubMode
import com.roadlens.app.domain.model.ScanOperationalMode
import com.roadlens.app.domain.util.PermissionHelper
import com.roadlens.app.ui.components.DemoExitNoticeDialog
import com.roadlens.app.ui.components.DemoReturnToLiveFab
import com.roadlens.app.ui.components.DemoStopScanExitDialog
import com.roadlens.app.ui.components.DemoTransitionSnackbarHost
import com.roadlens.app.ui.components.MoreMenuSheet
import com.roadlens.app.ui.components.RoadLensBottomBar
import com.roadlens.app.ui.components.rememberDemoTransitionSnackbarHostState
import com.roadlens.app.ui.navigation.RoadLensTab
import com.roadlens.app.ui.screens.DemoVideoReplayScreen
import com.roadlens.app.ui.screens.HazardMapScreen
import com.roadlens.app.ui.screens.HomeScreen
import com.roadlens.app.ui.screens.ReportScreen
import com.roadlens.app.ui.screens.ReviewScreen
import com.roadlens.app.ui.screens.ScanScreen
import com.roadlens.app.ui.screens.SplashScreen
import com.roadlens.app.ui.viewmodel.CameraScanLifecycleState
import com.roadlens.app.ui.viewmodel.DemoModeViewModel
import com.roadlens.app.ui.viewmodel.DemoVideoReplayViewModel
import com.roadlens.app.ui.viewmodel.MapViewModel
import com.roadlens.app.ui.viewmodel.ReportViewModel
import com.roadlens.app.ui.viewmodel.ReviewFilter
import com.roadlens.app.ui.viewmodel.ReviewViewModel
import com.roadlens.app.ui.viewmodel.ScanViewModel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

@Composable
fun RoadLensApp(
    viewModel: ScanViewModel,
    mapViewModel: MapViewModel,
    reportViewModel: ReportViewModel,
    reviewViewModel: ReviewViewModel,
    demoModeViewModel: DemoModeViewModel,
    demoVideoReplayViewModel: DemoVideoReplayViewModel,
    detector: RoadDefectDetector,
    showSplashInitially: Boolean = true
) {
    val context = LocalContext.current
    val uiState by viewModel.uiState.collectAsState()
    val demoModeState by demoModeViewModel.uiState.collectAsState()
    val replayState by demoVideoReplayViewModel.replayState.collectAsState()
    val coroutineScope = rememberCoroutineScope()
    var selectedTab by rememberSaveable(stateSaver = RoadLensTabSaver) { mutableStateOf(RoadLensTab.HOME) }
    var replayReturnTab by rememberSaveable(stateSaver = RoadLensTabSaver) { mutableStateOf(RoadLensTab.HOME) }
    var showDemoReplay by rememberSaveable { mutableStateOf(false) }
    var isMoreMenuOpen by rememberSaveable { mutableStateOf(false) }
    var pendingReturnToLiveGenId by rememberSaveable { mutableStateOf<Long?>(null) }
    var previousIsDemo by rememberSaveable { mutableStateOf(demoModeState.isDemo) }
    var isSplashVisible by rememberSaveable(showSplashInitially) { mutableStateOf(showSplashInitially) }

    val permissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { }
    LaunchedEffect(showSplashInitially, isSplashVisible) {
        if (showSplashInitially && isSplashVisible) { delay(1800); isSplashVisible = false }
    }
    LaunchedEffect(isSplashVisible) {
        if (!isSplashVisible && !PermissionHelper.hasAllScanPermissions(context)) permissionLauncher.launch(PermissionHelper.REQUIRED_SCAN_PERMISSIONS)
    }
    LaunchedEffect(demoModeState.modeContext.generationId, demoModeState.isDemo) {
        val exitedDemo = previousIsDemo && !demoModeState.isDemo
        previousIsDemo = demoModeState.isDemo
        if (!demoModeState.isDemo) {
            isMoreMenuOpen = false; showDemoReplay = false; pendingReturnToLiveGenId = null; replayReturnTab = RoadLensTab.HOME
            if (exitedDemo) selectedTab = RoadLensTab.HOME
        } else if (pendingReturnToLiveGenId != null && demoModeState.modeContext.generationId != pendingReturnToLiveGenId) {
            pendingReturnToLiveGenId = null
        }
    }
    val openDemoReplay: () -> Unit = {
        if (demoModeState.isDemo) {
            replayReturnTab = selectedTab
            isMoreMenuOpen = false
            showDemoReplay = true
            demoVideoReplayViewModel.ensureSampleDemoAnalysisStarted()
        }
    }
    val closeDemoReplay: () -> Unit = { showDemoReplay = false; selectedTab = replayReturnTab }
    BackHandler(enabled = showDemoReplay) { closeDemoReplay() }

    val imageLauncher = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (!demoModeState.isDemo || !viewModel.canUseDatasetLab()) return@rememberLauncherForActivityResult
        uri?.let {
            val bitmap = context.contentResolver.openInputStream(it)?.use { stream -> BitmapFactory.decodeStream(stream) }
            viewModel.setOperationalMode(ScanOperationalMode.DATASET_LAB); viewModel.setLabSubMode(DatasetLabSubMode.IMAGE)
            viewModel.analyzeImage(bitmap); selectedTab = RoadLensTab.SCAN
        }
    }
    val videoLauncher = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (!demoModeState.isDemo || !viewModel.canUseDatasetLab()) return@rememberLauncherForActivityResult
        uri?.let {
            viewModel.setOperationalMode(ScanOperationalMode.DATASET_LAB); viewModel.setLabSubMode(DatasetLabSubMode.VIDEO)
            viewModel.selectVideo(it); selectedTab = RoadLensTab.SCAN
        }
    }

    if (isSplashVisible) {
        SplashScreen()
    } else {
        val scanLifecycle = viewModel.cameraScanLifecycleState()
        val isTabSwitchingDisabled = uiState.cameraState.isScanning || scanLifecycle != CameraScanLifecycleState.IDLE
        val onStartDemoMode: () -> Unit = {
            if (!demoModeState.isTransitioning) coroutineScope.launch {
                if (demoModeViewModel.enterDemoMode().entersDemo()) isMoreMenuOpen = false
            }
        }
        val onExitDemoMode: () -> Unit = {
            if (demoModeState.isDemo && !demoModeState.isTransitioning) {
                val targetGenId = demoModeState.modeContext.generationId
                when (viewModel.cameraScanLifecycleState()) {
                    CameraScanLifecycleState.ACTIVE_SCANNING -> { isMoreMenuOpen = false; pendingReturnToLiveGenId = targetGenId }
                    CameraScanLifecycleState.STOPPING_DRAINING -> {
                        demoModeViewModel.requestExitDemoMode(targetGenId) { viewModel.awaitActiveScanDrain(targetGenId) }
                    }
                    CameraScanLifecycleState.IDLE -> demoModeViewModel.requestExitDemoMode(targetGenId, null)
                }
            }
        }
        val transitionSnackbarHostState = rememberDemoTransitionSnackbarHostState(
            message = demoModeState.transitionMessage,
            onDismissMessage = demoModeViewModel::clearTransitionMessage
        )
        Scaffold(
            containerColor = Color(0xFFF8FAFC),
            snackbarHost = { DemoTransitionSnackbarHost(transitionSnackbarHostState) },
            floatingActionButton = {
                if (demoModeState.isDemo) {
                    DemoReturnToLiveFab(
                        isTransitioning = demoModeState.isTransitioning,
                        onReturnToLive = onExitDemoMode,
                        isStoppingScan = demoModeState.isStoppingScan
                    )
                }
            },
            bottomBar = {
                if (!showDemoReplay) RoadLensBottomBar(selectedTab, { selectedTab = it }, isMoreSelected = isMoreMenuOpen, onMoreClick = { isMoreMenuOpen = true })
            }
        ) { innerPadding ->
            val navigateToDefectReview: (Long) -> Unit = { eventId -> reviewViewModel.openDefectForReview(eventId); selectedTab = RoadLensTab.REVIEW }
            if (showDemoReplay && demoModeState.isDemo) {
                DemoVideoReplayScreen(demoVideoReplayViewModel, closeDemoReplay, Modifier.padding(innerPadding))
            } else {
                when (selectedTab) {
                    RoadLensTab.HOME -> HomeScreen(uiState.metricsState, { selectedTab = RoadLensTab.SCAN }, Modifier.padding(innerPadding), { reviewViewModel.setStatusFilter(ReviewFilter.PENDING); selectedTab = RoadLensTab.REVIEW }, demoModeState.isDemo, replayState, openDemoReplay)
                    RoadLensTab.SCAN -> ScanScreen(uiState, viewModel, detector, { if (demoModeState.isDemo && viewModel.canUseDatasetLab()) imageLauncher.launch("image/*") }, { if (demoModeState.isDemo && viewModel.canUseDatasetLab()) videoLauncher.launch("video/*") }, Modifier.padding(innerPadding), { selectedTab = RoadLensTab.REPORT }, demoModeState.isDemo, isTabSwitchingDisabled, openDemoReplay)
                    RoadLensTab.MAP -> HazardMapScreen(viewModel = mapViewModel, onReviewDefect = navigateToDefectReview, modifier = Modifier.padding(innerPadding), isDemoMode = demoModeState.isDemo)
                    RoadLensTab.REPORT -> ReportScreen(viewModel = reportViewModel, onReviewDefect = navigateToDefectReview, modifier = Modifier.padding(innerPadding), isDemoMode = demoModeState.isDemo)
                    RoadLensTab.REVIEW -> ReviewScreen(viewModel = reviewViewModel, modifier = Modifier.padding(innerPadding), isDemoMode = demoModeState.isDemo)
                }
            }
        }
        if (isMoreMenuOpen) {
            MoreMenuSheet(demoModeState.isDemo, demoModeState.isTransitioning, demoModeState.transitionMessage, onStartDemoMode, onExitDemoMode, openDemoReplay, { isMoreMenuOpen = false })
        }
        pendingReturnToLiveGenId?.let { targetGenId ->
            DemoStopScanExitDialog(
                onCancel = { pendingReturnToLiveGenId = null },
                onConfirmStopAndExit = {
                    pendingReturnToLiveGenId = null
                    demoModeViewModel.requestExitDemoMode(targetGenId) { viewModel.stopActiveScanAndAwaitDrain(targetGenId) }
                }
            )
        }
        demoModeState.exitNotice?.takeIf { !demoModeState.isDemo }?.let { notice ->
            DemoExitNoticeDialog(notice) { demoModeViewModel.clearExitNotice() }
        }
    }
}

private fun ModeTransitionResult?.entersDemo(): Boolean =
    (this as? ModeTransitionResult.Switched)?.context?.isDemo == true || (this as? ModeTransitionResult.AlreadyInMode)?.context?.isDemo == true

internal val RoadLensTabSaver = Saver<RoadLensTab, String>(save = { it.name }, restore = { RoadLensTab.fromSavedName(it) })
