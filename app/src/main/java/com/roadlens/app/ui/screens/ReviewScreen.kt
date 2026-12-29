package com.roadlens.app.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.roadlens.app.data.local.entity.DetectionEventEntity
import com.roadlens.app.domain.model.DefectSeverity
import com.roadlens.app.domain.model.RoadDefectClass
import com.roadlens.app.ui.components.ReviewDetailSheet
import com.roadlens.app.ui.components.ReviewEmptyState
import com.roadlens.app.ui.components.ReviewErrorBanner
import com.roadlens.app.ui.components.ReviewErrorState
import com.roadlens.app.ui.components.ReviewInfoBanner
import com.roadlens.app.ui.components.ReviewLoadingState
import com.roadlens.app.ui.components.ReviewOptionalFiltersRow
import com.roadlens.app.ui.components.ReviewQueueCard
import com.roadlens.app.ui.components.ReviewStatusFilterRow
import com.roadlens.app.ui.viewmodel.ReviewFilter
import com.roadlens.app.ui.viewmodel.ReviewUiState
import com.roadlens.app.ui.viewmodel.ReviewViewModel

/**
 * Defect Review queue, filters, and detail inspection sheet.
 * Strictly under 200 lines per project engineering rules.
 */
@Composable
fun ReviewScreen(
    viewModel: ReviewViewModel,
    modifier: Modifier = Modifier,
    onDetectionClick: (DetectionEventEntity) -> Unit = {},
    isDemoMode: Boolean = false
) {
    val uiState by viewModel.uiState.collectAsState()
    ReviewScreenContent(
        uiState = uiState,
        onStatusFilterSelected = viewModel::setStatusFilter,
        onClassFilterSelected = viewModel::setClassFilter,
        onSeverityFilterSelected = viewModel::setSeverityFilter,
        onClearOptionalFilters = { viewModel.setClassFilter(null); viewModel.setSeverityFilter(null) },
        onRetry = viewModel::retryQueueLoad,
        onDismissError = viewModel::clearMessages,
        onDetectionClick = { event -> viewModel.selectEvent(event.eventId); onDetectionClick(event) },
        onDismissDetail = viewModel::clearSelection,
        onConfirmDetail = { viewModel.confirmDetection() },
        onDismissDetailDetection = { viewModel.dismissDetection() },
        onReopenDetail = { viewModel.reopenDetection() },
        onRelabelDetail = { viewModel.relabelDetection(it) },
        onAssignSeverityDetail = { viewModel.assignSeverity(it) },
        onClearSeverityDetail = { viewModel.clearSeverity() },
        onUpdateNotesDetail = { viewModel.updateNotes(it) },
        onClearNotesDetail = { viewModel.clearNotes() },
        modifier = modifier,
        isDemoMode = isDemoMode
    )
}

@Composable
internal fun ReviewScreenContent(
    uiState: ReviewUiState,
    onStatusFilterSelected: (ReviewFilter) -> Unit,
    onClassFilterSelected: (RoadDefectClass?) -> Unit,
    onSeverityFilterSelected: (DefectSeverity?) -> Unit,
    onClearOptionalFilters: () -> Unit,
    onRetry: () -> Unit,
    onDismissError: () -> Unit,
    onDetectionClick: (DetectionEventEntity) -> Unit,
    modifier: Modifier = Modifier,
    onDismissDetail: () -> Unit = {},
    onConfirmDetail: () -> Unit = {},
    onDismissDetailDetection: () -> Unit = {},
    onReopenDetail: () -> Unit = {},
    onRelabelDetail: (RoadDefectClass) -> Unit = {},
    onAssignSeverityDetail: (DefectSeverity) -> Unit = {},
    onClearSeverityDetail: () -> Unit = {},
    onUpdateNotesDetail: (String) -> Unit = {},
    onClearNotesDetail: () -> Unit = {},
    isDemoMode: Boolean = false
) {
    val brandNavy = Color(0xFF0B1F3A)
    val hasOptionalFilters = uiState.classFilter != null || uiState.severityFilter != null
    val isDetailOpen = uiState.selectedEvent != null || uiState.isDetailLoading
    val queueErrorMessage = if (!isDetailOpen) uiState.errorMessage else null

    if (isDetailOpen) {
        ReviewDetailSheet(
            uiState = uiState,
            onDismiss = onDismissDetail,
            onConfirm = onConfirmDetail,
            onDismissDetection = onDismissDetailDetection,
            onReopen = onReopenDetail,
            onClearMessages = onDismissError,
            onRelabel = onRelabelDetail,
            onAssignSeverity = onAssignSeverityDetail,
            onClearSeverity = onClearSeverityDetail,
            onUpdateNotes = onUpdateNotesDetail,
            onClearNotes = onClearNotesDetail
        )
    }

    Column(modifier = modifier.fillMaxSize().background(Color(0xFFF8FAFC)).padding(horizontal = 16.dp, vertical = 12.dp)) {
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            Column {
                Text("Defect Review", fontWeight = FontWeight.Bold, fontSize = 22.sp, color = brandNavy)
                Text("Audit AI detections & filter inspection queue", fontSize = 12.sp, color = Color(0xFF6B7280))
            }
            Surface(color = Color(0xFFCCFBF1), shape = RoundedCornerShape(10.dp)) {
                Text("${uiState.pendingCount} pending", color = Color(0xFF0F766E), fontSize = 11.sp, fontWeight = FontWeight.Bold, modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp))
            }
        }

        Spacer(Modifier.height(12.dp))
        ReviewStatusFilterRow(uiState.statusFilter, uiState.pendingCount, uiState.confirmedCount, uiState.dismissedCount, onStatusFilterSelected)

        Spacer(Modifier.height(8.dp))
        ReviewOptionalFiltersRow(uiState.classFilter, uiState.severityFilter, onClassFilterSelected, onSeverityFilterSelected, onClearOptionalFilters)

        if (queueErrorMessage != null && uiState.queue.isNotEmpty()) {
            Spacer(Modifier.height(10.dp))
            ReviewErrorBanner(queueErrorMessage, onRetry, onDismissError)
        } else if (!isDetailOpen && uiState.feedbackMessage != null) {
            Spacer(Modifier.height(10.dp))
            ReviewInfoBanner(uiState.feedbackMessage, onDismissError)
        }

        Spacer(Modifier.height(12.dp))
        Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
            when {
                uiState.isQueueLoading -> ReviewLoadingState(Modifier.align(Alignment.Center))
                queueErrorMessage != null && uiState.queue.isEmpty() -> ReviewErrorState(queueErrorMessage, onRetry, Modifier.align(Alignment.Center))
                uiState.queue.isEmpty() -> ReviewEmptyState(uiState.statusFilter, hasOptionalFilters, onClearOptionalFilters, Modifier.align(Alignment.Center))
                else -> LazyColumn(verticalArrangement = Arrangement.spacedBy(10.dp), contentPadding = PaddingValues(bottom = if (isDemoMode) 80.dp else 12.dp), modifier = Modifier.fillMaxSize()) {
                    item(key = "queue_summary") {
                        Text(
                            text = "Showing ${uiState.queue.size} detection${if (uiState.queue.size == 1) "" else "s"}",
                            color = Color(0xFF6B7280), fontSize = 11.sp, fontWeight = FontWeight.SemiBold
                        )
                    }
                    items(uiState.queue, key = { it.eventId }) { event ->
                        ReviewQueueCard(event = event, onClick = onDetectionClick)
                    }
                }
            }
        }
    }
}
