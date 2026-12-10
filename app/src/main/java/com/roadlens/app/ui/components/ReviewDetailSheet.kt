package com.roadlens.app.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.roadlens.app.domain.model.DefectSeverity
import com.roadlens.app.domain.model.RoadDefectClass
import com.roadlens.app.ui.viewmodel.ReviewUiState

/**
 * ModalBottomSheet for defect inspection, evidence viewer, status actions,
 * Stage 2B reviewer controls, and chronological audit timeline.
 * Strictly under 200 lines per project engineering rules.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ReviewDetailSheet(
    uiState: ReviewUiState,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
    onDismissDetection: () -> Unit,
    onReopen: () -> Unit,
    onClearMessages: () -> Unit,
    modifier: Modifier = Modifier,
    onRelabel: (RoadDefectClass) -> Unit = {},
    onAssignSeverity: (DefectSeverity) -> Unit = {},
    onClearSeverity: () -> Unit = {},
    onUpdateNotes: (String) -> Unit = {},
    onClearNotes: () -> Unit = {}
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val event = uiState.selectedEvent
    var showFullViewer by remember(event?.eventId) { mutableStateOf(false) }

    if (showFullViewer && event != null) {
        val siblings = remember(event.eventId, uiState.sameFrameDetections) {
            uiState.sameFrameDetections.filter { it.eventId != event.eventId }
        }
        EvidenceViewerDialog(
            event = event,
            onDismiss = { showFullViewer = false },
            relatedEvents = siblings,
            reviewActions = uiState.auditHistory,
            onReviewDefect = null
        )
    }

    ModalBottomSheet(
        onDismissRequest = { if (!uiState.isSaving) onDismiss() },
        sheetState = sheetState,
        containerColor = Color.White,
        modifier = modifier
    ) {
        Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp).padding(bottom = 24.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("Defect Inspection", fontSize = 18.sp, fontWeight = FontWeight.Bold, color = Color(0xFF0B1F3A))
                TextButton(
                    onClick = { if (!uiState.isSaving) onDismiss() },
                    enabled = !uiState.isSaving,
                    contentPadding = PaddingValues(horizontal = 8.dp)
                ) {
                    Text("Close", fontWeight = FontWeight.SemiBold, color = if (uiState.isSaving) Color(0xFF94A3B8) else Color(0xFF475569))
                }
            }
            HorizontalDivider(color = Color(0xFFE2E8F0))
            Spacer(Modifier.height(12.dp))

            if (event == null || uiState.isDetailLoading) {
                Box(modifier = Modifier.fillMaxWidth().padding(vertical = 36.dp), contentAlignment = Alignment.Center) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        CircularProgressIndicator(color = Color(0xFF0EA5A4))
                        Spacer(Modifier.height(10.dp))
                        Text("Loading detection details...", color = Color(0xFF64748B), fontSize = 13.sp)
                    }
                }
            } else {
                Column(
                    modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(14.dp)
                ) {
                    ReviewDetailEvidenceSection(event, uiState.sameFrameDetections, onOpenFullViewer = { showFullViewer = true })
                    ReviewDetailMetadataSection(event, uiState.selectedSession)
                    HorizontalDivider(color = Color(0xFFE2E8F0))
                    ReviewDetailActionBar(
                        event = event,
                        isSaving = uiState.isSaving,
                        errorMessage = uiState.errorMessage,
                        feedbackMessage = uiState.feedbackMessage,
                        onConfirm = onConfirm,
                        onDismissDetection = onDismissDetection,
                        onReopen = onReopen,
                        onClearMessages = onClearMessages
                    )
                    HorizontalDivider(color = Color(0xFFE2E8F0))
                    ReviewControlsSection(
                        event = event,
                        isSaving = uiState.isSaving,
                        onRelabel = onRelabel,
                        onAssignSeverity = onAssignSeverity,
                        onClearSeverity = onClearSeverity,
                        onUpdateNotes = onUpdateNotes,
                        onClearNotes = onClearNotes
                    )
                    HorizontalDivider(color = Color(0xFFE2E8F0))
                    ReviewAuditTimelineSection(
                        auditHistory = uiState.auditHistory,
                        isAuditLoading = uiState.isAuditLoading
                    )
                }
            }
        }
    }
}
