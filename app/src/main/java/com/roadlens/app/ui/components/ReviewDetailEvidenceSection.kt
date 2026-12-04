package com.roadlens.app.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import com.roadlens.app.data.local.entity.DetectionEventEntity
import com.roadlens.app.ui.util.rememberEvidenceImageState
import java.io.File

/**
 * Inline original/annotated dynamic evidence viewer section for the Review detail sheet.
 * Strictly under 200 lines per project engineering rules.
 */
@Composable
internal fun ReviewDetailEvidenceSection(
    event: DetectionEventEntity,
    sameFrameDetections: List<DetectionEventEntity>,
    onOpenFullViewer: () -> Unit,
    modifier: Modifier = Modifier
) {
    val siblings = remember(event.eventId, sameFrameDetections) {
        sameFrameDetections.filter { it.eventId != event.eventId }
    }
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

    Column(modifier = modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(
                    selected = !showOriginal,
                    onClick = { showOriginal = false },
                    enabled = hasAnnotatedSource,
                    label = { Text("Annotated", fontSize = 12.sp) }
                )
                FilterChip(
                    selected = showOriginal,
                    onClick = { showOriginal = true },
                    enabled = !event.originalEvidencePath.isNullOrBlank(),
                    label = { Text("Original", fontSize = 12.sp) }
                )
            }
            if (hasAnnotatedSource) {
                TextButton(onClick = onOpenFullViewer, contentPadding = PaddingValues(horizontal = 8.dp)) {
                    Text("Full Viewer", fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = Color(0xFF0EA5A4))
                }
            }
        }

        Spacer(Modifier.height(8.dp))
        DynamicEvidenceImageBox(
            loadState = loadState,
            showOriginal = showOriginal,
            drawDynamicOverlay = drawDynamicOverlay,
            primaryEvent = event,
            relatedEvents = siblings
        )

        Spacer(Modifier.height(10.dp))
        EvidenceClassificationPanel(
            event = event,
            relatedEventsCount = siblings.size
        )
    }
}
