package com.roadlens.app.ui

import android.graphics.BitmapFactory
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Scaffold
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import com.roadlens.app.ai.RoadDefectDetector
import com.roadlens.app.domain.model.DatasetLabSubMode
import com.roadlens.app.domain.model.ScanOperationalMode
import com.roadlens.app.domain.util.PermissionHelper
import com.roadlens.app.ui.components.RoadLensBottomBar
import com.roadlens.app.ui.navigation.RoadLensTab
import com.roadlens.app.ui.screens.HazardMapScreen
import com.roadlens.app.ui.screens.HomeScreen
import com.roadlens.app.ui.screens.ReportScreen
import com.roadlens.app.ui.screens.ReviewScreen
import com.roadlens.app.ui.screens.ScanScreen
import com.roadlens.app.ui.screens.SplashScreen
import com.roadlens.app.ui.viewmodel.MapViewModel
import com.roadlens.app.ui.viewmodel.ReportViewModel
import com.roadlens.app.ui.viewmodel.ReviewFilter
import com.roadlens.app.ui.viewmodel.ReviewViewModel
import com.roadlens.app.ui.viewmodel.ScanViewModel
import kotlinx.coroutines.delay

/**
 * Root Compose shell coordinating top-level tab navigation and ViewModel wiring.
 * Maintained well below 200 lines strictly per project engineering rules.
 */
@Composable
fun RoadLensApp(
    viewModel: ScanViewModel,
    mapViewModel: MapViewModel,
    reportViewModel: ReportViewModel,
    reviewViewModel: ReviewViewModel,
    detector: RoadDefectDetector,
    showSplashInitially: Boolean = true
) {
    val context = LocalContext.current
    val uiState by viewModel.uiState.collectAsState()
    var selectedTab by rememberSaveable(stateSaver = RoadLensTabSaver) {
        mutableStateOf(RoadLensTab.HOME)
    }
    var isSplashVisible by rememberSaveable(showSplashInitially) {
        mutableStateOf(showSplashInitially)
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { /* permissions updated */ }

    LaunchedEffect(showSplashInitially, isSplashVisible) {
        if (showSplashInitially && isSplashVisible) {
            delay(1800)
            isSplashVisible = false
        }
    }

    LaunchedEffect(isSplashVisible) {
        if (!isSplashVisible && !PermissionHelper.hasAllScanPermissions(context)) {
            permissionLauncher.launch(PermissionHelper.REQUIRED_SCAN_PERMISSIONS)
        }
    }

    val imageLauncher = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        uri?.let {
            val bitmap = context.contentResolver.openInputStream(it)?.use { s -> BitmapFactory.decodeStream(s) }
            viewModel.setOperationalMode(ScanOperationalMode.DATASET_LAB)
            viewModel.setLabSubMode(DatasetLabSubMode.IMAGE)
            viewModel.analyzeImage(bitmap)
            selectedTab = RoadLensTab.SCAN
        }
    }

    val videoLauncher = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        uri?.let {
            viewModel.setOperationalMode(ScanOperationalMode.DATASET_LAB)
            viewModel.setLabSubMode(DatasetLabSubMode.VIDEO)
            viewModel.selectVideo(it)
            selectedTab = RoadLensTab.SCAN
        }
    }

    if (isSplashVisible) {
        SplashScreen()
    } else {
        Scaffold(
            containerColor = Color(0xFFF8FAFC),
            bottomBar = {
                RoadLensBottomBar(
                    selectedTab = selectedTab,
                    onTabSelected = { selectedTab = it }
                )
            }
        ) { innerPadding ->
            val navigateToDefectReview: (Long) -> Unit = { eventId ->
                reviewViewModel.openDefectForReview(eventId)
                selectedTab = RoadLensTab.REVIEW
            }
            when (selectedTab) {
                RoadLensTab.HOME -> HomeScreen(
                    metrics = uiState.metricsState,
                    onStartScan = { selectedTab = RoadLensTab.SCAN },
                    onOpenPendingReview = {
                        reviewViewModel.setStatusFilter(ReviewFilter.PENDING)
                        selectedTab = RoadLensTab.REVIEW
                    },
                    modifier = Modifier.padding(innerPadding)
                )
                RoadLensTab.SCAN -> ScanScreen(
                    uiState = uiState,
                    viewModel = viewModel,
                    detector = detector,
                    onChooseImage = { imageLauncher.launch("image/*") },
                    onChooseVideo = { videoLauncher.launch("video/*") },
                    onNavigateToReport = { selectedTab = RoadLensTab.REPORT },
                    modifier = Modifier.padding(innerPadding)
                )
                RoadLensTab.MAP -> HazardMapScreen(
                    viewModel = mapViewModel,
                    onReviewDefect = navigateToDefectReview,
                    modifier = Modifier.padding(innerPadding)
                )
                RoadLensTab.REPORT -> ReportScreen(
                    viewModel = reportViewModel,
                    onReviewDefect = navigateToDefectReview,
                    modifier = Modifier.padding(innerPadding)
                )
                RoadLensTab.REVIEW -> ReviewScreen(
                    viewModel = reviewViewModel,
                    modifier = Modifier.padding(innerPadding)
                )
            }
        }
    }
}

internal val RoadLensTabSaver = Saver<RoadLensTab, String>(
    save = { it.name },
    restore = { RoadLensTab.fromSavedName(it) }
)
