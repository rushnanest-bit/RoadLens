package com.roadlens.app.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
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
import com.roadlens.app.domain.model.ReviewStatus

private enum class PendingConfirmationType { DISMISS, REOPEN }

/**
 * Status action controls (Confirm, Dismiss with confirmation, Reopen with confirmation),
 * saving indicator, and feedback/error banners for Stage 2A defect review.
 * Strictly under 200 lines per project engineering rules.
 */
@Composable
internal fun ReviewDetailActionBar(
    event: DetectionEventEntity,
    isSaving: Boolean,
    errorMessage: String?,
    feedbackMessage: String?,
    onConfirm: () -> Unit,
    onDismissDetection: () -> Unit,
    onReopen: () -> Unit,
    onClearMessages: () -> Unit,
    modifier: Modifier = Modifier
) {
    var pendingConfirmation by remember(event.eventId) { mutableStateOf<PendingConfirmationType?>(null) }
    val status = ReviewStatus.fromDbValue(event.reviewStatus) ?: ReviewStatus.PENDING

    pendingConfirmation?.let { confirmation ->
        ReviewStatusConfirmationDialog(
            type = confirmation,
            onCancel = { pendingConfirmation = null },
            onProceed = {
                pendingConfirmation = null
                when (confirmation) {
                    PendingConfirmationType.DISMISS -> onDismissDetection()
                    PendingConfirmationType.REOPEN -> onReopen()
                }
            }
        )
    }

    Column(modifier = modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        errorMessage?.let { msg ->
            StatusMessageBanner(msg, Color(0xFFFEF2F2), Color(0xFF991B1B), onClearMessages)
        }
        feedbackMessage?.let { msg ->
            StatusMessageBanner(msg, Color(0xFFCCFBF1), Color(0xFF0F766E), onClearMessages)
        }

        if (isSaving) {
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp, color = Color(0xFF0EA5A4))
                Spacer(Modifier.width(8.dp))
                Text("Saving review status...", fontSize = 12.sp, color = Color(0xFF475569), fontWeight = FontWeight.Medium)
            }
        }

        when (status) {
            ReviewStatus.PENDING -> Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
                Button(
                    onClick = { if (!isSaving) onConfirm() },
                    enabled = !isSaving,
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF0EA5A4)),
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.weight(1f)
                ) {
                    Text("Confirm Defect", color = Color.White, fontWeight = FontWeight.Bold, fontSize = 13.sp)
                }
                OutlinedButton(
                    onClick = { if (!isSaving) pendingConfirmation = PendingConfirmationType.DISMISS },
                    enabled = !isSaving,
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.weight(1f)
                ) {
                    Text("Dismiss", color = Color(0xFFDC2626), fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
                }
            }
            ReviewStatus.CONFIRMED, ReviewStatus.DISMISSED -> OutlinedButton(
                onClick = { if (!isSaving) pendingConfirmation = PendingConfirmationType.REOPEN },
                enabled = !isSaving,
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Text("Reopen as Pending", color = Color(0xFF0B1F3A), fontWeight = FontWeight.Bold, fontSize = 13.sp)
            }
        }
    }
}

@Composable
private fun StatusMessageBanner(message: String, bgColor: Color, textColor: Color, onClear: () -> Unit) {
    Surface(color = bgColor, shape = RoundedCornerShape(10.dp), modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(message, color = textColor, fontSize = 12.sp, fontWeight = FontWeight.Medium, modifier = Modifier.weight(1f))
            TextButton(onClick = onClear, contentPadding = PaddingValues(horizontal = 6.dp)) {
                Text("OK", color = textColor, fontSize = 11.sp, fontWeight = FontWeight.Bold)
            }
        }
    }
}

@Composable
private fun ReviewStatusConfirmationDialog(
    type: PendingConfirmationType,
    onCancel: () -> Unit,
    onProceed: () -> Unit
) {
    val isDismiss = type == PendingConfirmationType.DISMISS
    AlertDialog(
        onDismissRequest = onCancel,
        title = {
            Text(
                text = if (isDismiss) "Dismiss Detection?" else "Reopen Detection?",
                fontWeight = FontWeight.Bold,
                color = Color(0xFF0B1F3A)
            )
        },
        text = {
            Text(
                text = if (isDismiss) {
                    "Dismissed detections are excluded from active hazard statistics, while remaining available in the Dismissed filter and audit history."
                } else {
                    "Reopening returns this detection to Pending review and preserves any existing classification corrections, severity, and reviewer notes."
                },
                fontSize = 13.sp,
                color = Color(0xFF475569)
            )
        },
        confirmButton = {
            Button(
                onClick = onProceed,
                colors = ButtonDefaults.buttonColors(containerColor = if (isDismiss) Color(0xFFDC2626) else Color(0xFF0B1F3A)),
                shape = RoundedCornerShape(10.dp)
            ) {
                Text(if (isDismiss) "Confirm Dismiss" else "Confirm Reopen", color = Color.White, fontWeight = FontWeight.Bold)
            }
        },
        dismissButton = {
            TextButton(onClick = onCancel) {
                Text("Cancel", color = Color(0xFF64748B), fontWeight = FontWeight.SemiBold)
            }
        },
        containerColor = Color.White,
        shape = RoundedCornerShape(16.dp)
    )
}
