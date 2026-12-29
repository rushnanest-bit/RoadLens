package com.roadlens.app.ui.screens

import androidx.annotation.VisibleForTesting
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.PrimaryTabRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.roadlens.app.ai.RoadDefectDetector
import com.roadlens.app.domain.model.RoadDetection
import com.roadlens.app.domain.model.ScanOperationalMode
import com.roadlens.app.ui.components.CameraScanSection
import com.roadlens.app.ui.components.DatasetLabSection
import com.roadlens.app.ui.viewmodel.ScanScreenUiState
import com.roadlens.app.ui.viewmodel.ScanViewModel

/**
 * Main scanning screen supporting camera-only LIVE scanning and Demo-only Sample Demo + Dataset Lab.
 * Production callers cannot inject a fake scanner; only the internal test-only overload accepts scannerContent.
 */
@Composable
fun ScanScreen(
    uiState: ScanScreenUiState,
    viewModel: ScanViewModel,
    detector: RoadDefectDetector,
    onChooseImage: () -> Unit,
    onChooseVideo: () -> Unit,
    modifier: Modifier = Modifier,
    onNavigateToReport: () -> Unit = {},
    isDemoMode: Boolean = false,
    isTabSwitchingDisabled: Boolean = false,
    onPlaySampleDemo: () -> Unit = {}
) {
    ScanScreenContent(
        uiState, viewModel, detector, onChooseImage, onChooseVideo,
        modifier = modifier, isDemoMode = isDemoMode,
        isTabSwitchingDisabled = isTabSwitchingDisabled, onPlaySampleDemo = onPlaySampleDemo
    ) { CameraScanSection(uiState.cameraState, viewModel, detector, onNavigateToReport) }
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
    onNavigateToReport: () -> Unit = {},
    isDemoMode: Boolean = false,
    isTabSwitchingDisabled: Boolean = false,
    onPlaySampleDemo: () -> Unit = {}
) {
    ScanScreenContent(
        uiState, viewModel, detector, onChooseImage, onChooseVideo,
        modifier = modifier, isDemoMode = isDemoMode,
        isTabSwitchingDisabled = isTabSwitchingDisabled, onPlaySampleDemo = onPlaySampleDemo
    ) { CameraScanSection(uiState.cameraState, viewModel, detector, scannerContent, onNavigateToReport) }
}

@Composable
private fun ScanScreenContent(
    uiState: ScanScreenUiState,
    viewModel: ScanViewModel,
    detector: RoadDefectDetector,
    onChooseImage: () -> Unit,
    onChooseVideo: () -> Unit,
    modifier: Modifier,
    isDemoMode: Boolean,
    isTabSwitchingDisabled: Boolean,
    onPlaySampleDemo: () -> Unit,
    cameraSection: @Composable () -> Unit
) {
    val brandNavy = Color(0xFF0B1F3A)
    Column(
        modifier = modifier.fillMaxSize().verticalScroll(rememberScrollState())
            .padding(start = 16.dp, top = 16.dp, end = 16.dp, bottom = if (isDemoMode) 88.dp else 16.dp)
    ) {
        if (isDemoMode) {
            SampleDemoEntryCard(onPlaySampleDemo = onPlaySampleDemo)
            Spacer(Modifier.height(14.dp))
            ScanModeTabRow(uiState.operationalMode, brandNavy, isTabSwitchingDisabled) { viewModel.setOperationalMode(it) }
            Spacer(Modifier.height(16.dp))
            if (uiState.operationalMode == ScanOperationalMode.DATASET_LAB) {
                DatasetLabSection(uiState, viewModel, detector, onChooseImage, onChooseVideo)
                return
            }
        }
        cameraSection()
    }
}

@Composable
private fun SampleDemoEntryCard(onPlaySampleDemo: () -> Unit) {
    Surface(color = Color(0xFFE6F7F5), shape = RoundedCornerShape(14.dp), modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Sample Demo", color = Color(0xFF0B1F3A), fontSize = 16.sp, fontWeight = FontWeight.Bold)
            Text(
                "Open the bundled road video replay with YOLO11n inside isolated Demo data.",
                color = Color(0xFF475569),
                fontSize = 12.sp
            )
            Button(
                onClick = onPlaySampleDemo,
                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF0B1F3A), contentColor = Color.White),
                shape = RoundedCornerShape(10.dp)
            ) {
                Text("Play Sample Demo", fontWeight = FontWeight.SemiBold)
            }
        }
    }
}

@Composable
private fun ScanModeTabRow(
    selectedMode: ScanOperationalMode,
    brandNavy: Color,
    isTabSwitchingDisabled: Boolean,
    onSelectMode: (ScanOperationalMode) -> Unit
) {
    PrimaryTabRow(
        selectedTabIndex = selectedMode.ordinal,
        containerColor = Color.White,
        contentColor = brandNavy,
        modifier = Modifier.clip(RoundedCornerShape(12.dp))
    ) {
        ScanOperationalMode.entries.forEach { mode ->
            Tab(
                selected = selectedMode == mode,
                enabled = !isTabSwitchingDisabled,
                onClick = { if (!isTabSwitchingDisabled) onSelectMode(mode) },
                text = { Text(mode.title, fontWeight = FontWeight.Bold) }
            )
        }
    }
}
