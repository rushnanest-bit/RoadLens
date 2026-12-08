package com.roadlens.app.ui.screens

import androidx.annotation.VisibleForTesting
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.PrimaryTabRow
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.roadlens.app.ai.RoadDefectDetector
import com.roadlens.app.domain.model.RoadDetection
import com.roadlens.app.domain.model.ScanOperationalMode
import com.roadlens.app.ui.components.CameraScanSection
import com.roadlens.app.ui.components.DatasetLabSection
import com.roadlens.app.ui.viewmodel.ScanScreenUiState
import com.roadlens.app.ui.viewmodel.ScanViewModel

/**
 * Main scanning screen supporting Live Fleet CameraX scan and the isolated Dataset Lab test bench.
 * Production callers cannot inject a fake scanner; only the internal test-only overload accepts scannerContent.
 * Strictly under 120 lines per project engineering rules.
 */
@Composable
fun ScanScreen(
    uiState: ScanScreenUiState,
    viewModel: ScanViewModel,
    detector: RoadDefectDetector,
    onChooseImage: () -> Unit,
    onChooseVideo: () -> Unit,
    modifier: Modifier = Modifier,
    onNavigateToReport: () -> Unit = {}
) {
    val brandNavy = Color(0xFF0B1F3A)
    Column(modifier = modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp)) {
        ScanModeTabRow(uiState.operationalMode, brandNavy) { viewModel.setOperationalMode(it) }
        Spacer(Modifier.height(16.dp))
        when (uiState.operationalMode) {
            ScanOperationalMode.LIVE_SCAN -> CameraScanSection(uiState.cameraState, viewModel, detector, onNavigateToReport)
            ScanOperationalMode.DATASET_LAB -> DatasetLabSection(uiState, viewModel, detector, onChooseImage, onChooseVideo)
        }
    }
}

@VisibleForTesting(otherwise = VisibleForTesting.NONE)
@Composable
internal fun ScanScreen(
    uiState: ScanScreenUiState,
    viewModel: ScanViewModel,
    detector: RoadDefectDetector,
    onChooseImage: () -> Unit,
    onChooseVideo: () -> Unit,
    scannerContent: @Composable (RoadDefectDetector, Boolean, (List<RoadDetection>, Long) -> Unit) -> Unit,
    modifier: Modifier = Modifier,
    onNavigateToReport: () -> Unit = {}
) {
    val brandNavy = Color(0xFF0B1F3A)
    Column(modifier = modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp)) {
        ScanModeTabRow(uiState.operationalMode, brandNavy) { viewModel.setOperationalMode(it) }
        Spacer(Modifier.height(16.dp))
        when (uiState.operationalMode) {
            ScanOperationalMode.LIVE_SCAN -> CameraScanSection(uiState.cameraState, viewModel, detector, scannerContent, onNavigateToReport)
            ScanOperationalMode.DATASET_LAB -> DatasetLabSection(uiState, viewModel, detector, onChooseImage, onChooseVideo)
        }
    }
}

@Composable
private fun ScanModeTabRow(
    selectedMode: ScanOperationalMode,
    brandNavy: Color,
    onSelectMode: (ScanOperationalMode) -> Unit
) {
    PrimaryTabRow(
        selectedTabIndex = selectedMode.ordinal,
        containerColor = Color.White,
        contentColor = brandNavy,
        modifier = Modifier.clip(RoundedCornerShape(12.dp))
    ) {
        ScanOperationalMode.entries.forEach { mode ->
            Tab(selected = selectedMode == mode, onClick = { onSelectMode(mode) }, text = { Text(mode.title, fontWeight = FontWeight.Bold) })
        }
    }
}
