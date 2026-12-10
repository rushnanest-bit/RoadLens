package com.roadlens.app.ui.components

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.roadlens.app.data.local.entity.DetectionEventEntity
import com.roadlens.app.data.local.entity.ReviewActionEntity
import com.roadlens.app.domain.util.effectiveClassName
import com.roadlens.app.ui.util.rememberEvidenceImageState
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Modal viewer for inspecting captured Original and dynamically Annotated road defect evidence offline.
 * Strictly under 150 lines per project engineering rules.
 */
@Composable
fun EvidenceViewerDialog(
    event: DetectionEventEntity,
    onDismiss: () -> Unit,
    relatedEvents: List<DetectionEventEntity> = emptyList(),
    reviewActions: List<ReviewActionEntity> = emptyList(),
    onReviewDefect: ((Long) -> Unit)? = null
) {
    val brandNavy = Color(0xFF0B1F3A)
    val hasAnnotatedSource = !event.originalEvidencePath.isNullOrBlank() || !event.evidencePath.isNullOrBlank()
    var showOriginal by remember(event.eventId, event.evidencePath, event.originalEvidencePath) {
        mutableStateOf(false)
    }
    val hasLiveOriginal = remember(showOriginal, event.originalEvidencePath) {
        !event.originalEvidencePath.isNullOrBlank() && File(event.originalEvidencePath).exists()
    }
    val drawDynamicOverlay = !showOriginal && hasLiveOriginal
    val activePath = when {
        showOriginal -> event.originalEvidencePath
        hasLiveOriginal -> event.originalEvidencePath
        !event.evidencePath.isNullOrBlank() -> event.evidencePath
        else -> event.originalEvidencePath
    }
    val loadState by rememberEvidenceImageState(activePath, maxDimensionPx = 1080)
    val formattedDate = remember(event.capturedAt) {
        SimpleDateFormat("MMM dd, yyyy • HH:mm:ss", Locale.getDefault()).format(Date(event.capturedAt))
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(event.effectiveClassName, fontWeight = FontWeight.Bold, fontSize = 17.sp, color = brandNavy, modifier = Modifier.weight(1f))
                Surface(color = Color(0xFFE0F2FE), shape = RoundedCornerShape(6.dp)) {
                    Text(
                        "${(event.confidence * 100).toInt()}%",
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                        fontWeight = FontWeight.Bold,
                        fontSize = 12.sp,
                        color = brandNavy
                    )
                }
            }
        },
        text = {
            Column(modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState())) {
                val chipColors = FilterChipDefaults.filterChipColors(
                    labelColor = brandNavy,
                    selectedContainerColor = Color(0xFFCCFBF1),
                    selectedLabelColor = Color(0xFF0F766E),
                    disabledLabelColor = Color(0xFF94A3B8)
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                    FilterChip(
                        selected = !showOriginal,
                        onClick = { showOriginal = false },
                        enabled = hasAnnotatedSource,
                        colors = chipColors,
                        label = { Text("Annotated", fontSize = 12.sp) }
                    )
                    FilterChip(
                        selected = showOriginal,
                        onClick = { showOriginal = true },
                        enabled = !event.originalEvidencePath.isNullOrBlank(),
                        colors = chipColors,
                        label = { Text("Original", fontSize = 12.sp) }
                    )
                }
                Spacer(Modifier.height(10.dp))

                DynamicEvidenceImageBox(
                    loadState = loadState,
                    showOriginal = showOriginal,
                    drawDynamicOverlay = drawDynamicOverlay,
                    primaryEvent = event,
                    relatedEvents = relatedEvents
                )

                Spacer(Modifier.height(10.dp))
                EvidenceClassificationPanel(event = event, relatedEventsCount = relatedEvents.size)

                Spacer(Modifier.height(8.dp))
                val lat = event.latitude?.let { String.format(Locale.US, "%.5f", it) } ?: "N/A"
                val lon = event.longitude?.let { String.format(Locale.US, "%.5f", it) } ?: "N/A"
                Text("Captured: $formattedDate", fontSize = 12.sp, color = Color(0xFF4B5563))
                Text("Location (${event.locationSource}): $lat, $lon", fontSize = 12.sp, color = Color(0xFF4B5563))

                Spacer(Modifier.height(10.dp))
                EvidenceReviewDetailsSection(
                    event = event,
                    reviewActions = reviewActions,
                    onReviewDefect = onReviewDefect
                )
            }
        },
        confirmButton = {
            Button(
                onClick = onDismiss,
                colors = ButtonDefaults.buttonColors(containerColor = brandNavy),
                shape = RoundedCornerShape(10.dp)
            ) {
                Text("Close Viewer", color = Color.White, fontWeight = FontWeight.SemiBold)
            }
        },
        containerColor = Color.White,
        shape = RoundedCornerShape(16.dp)
    )
}
