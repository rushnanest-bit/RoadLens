package com.roadlens.app.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.roadlens.app.ui.viewmodel.ReviewFilter

/**
 * Loading, empty, informational, and error UI state composables for the Defect Review queue.
 * Strictly under 200 lines per project engineering rules.
 */
@Composable
internal fun ReviewErrorBanner(
    message: String,
    onRetry: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier
) {
    Surface(color = Color(0xFFFEF2F2), shape = RoundedCornerShape(10.dp), modifier = modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(message, color = Color(0xFF991B1B), fontSize = 12.sp, modifier = Modifier.weight(1f))
            TextButton(onClick = onRetry, contentPadding = PaddingValues(horizontal = 8.dp)) {
                Text("Retry", color = Color(0xFF991B1B), fontWeight = FontWeight.Bold, fontSize = 12.sp)
            }
            TextButton(onClick = onDismiss, contentPadding = PaddingValues(horizontal = 6.dp)) {
                Text("Dismiss", color = Color(0xFF6B7280), fontSize = 12.sp)
            }
        }
    }
}

@Composable
internal fun ReviewInfoBanner(
    message: String,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier
) {
    Surface(
        color = Color(0xFFF1F5F9),
        shape = RoundedCornerShape(10.dp),
        border = BorderStroke(1.dp, Color(0xFFCBD5E1)),
        modifier = modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(message, color = Color(0xFF0B1F3A), fontSize = 12.sp, modifier = Modifier.weight(1f))
            TextButton(onClick = onDismiss, contentPadding = PaddingValues(horizontal = 6.dp)) {
                Text("Dismiss", color = Color(0xFF475569), fontWeight = FontWeight.SemiBold, fontSize = 12.sp)
            }
        }
    }
}

@Composable
internal fun ReviewLoadingState(modifier: Modifier = Modifier) {
    Column(modifier = modifier.padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        CircularProgressIndicator(color = Color(0xFF0EA5A4))
        Spacer(Modifier.height(12.dp))
        Text("Loading review queue...", color = Color(0xFF6B7280), fontSize = 13.sp)
    }
}

@Composable
internal fun ReviewErrorState(message: String, onRetry: () -> Unit, modifier: Modifier = Modifier) {
    Column(modifier = modifier.padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Text("Unable to load review queue", color = Color(0xFF991B1B), fontSize = 16.sp, fontWeight = FontWeight.Bold)
        Spacer(Modifier.height(6.dp))
        Text(message, color = Color(0xFF6B7280), fontSize = 13.sp, textAlign = TextAlign.Center)
        Spacer(Modifier.height(14.dp))
        Button(
            onClick = onRetry,
            colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF0B1F3A)),
            shape = RoundedCornerShape(10.dp)
        ) {
            Text("Retry", color = Color.White, fontWeight = FontWeight.Bold)
        }
    }
}

@Composable
internal fun ReviewEmptyState(
    statusFilter: ReviewFilter,
    hasOptionalFilters: Boolean,
    onClearOptionalFilters: () -> Unit,
    modifier: Modifier = Modifier
) {
    val (title, subtitle) = if (hasOptionalFilters) {
        "No matching detections" to "No detections match the selected classification or severity filters."
    } else when (statusFilter) {
        ReviewFilter.PENDING -> "No pending detections" to "All logged road defects have been reviewed."
        ReviewFilter.CONFIRMED -> "No confirmed detections" to "Confirmed road defects will appear here after review."
        ReviewFilter.DISMISSED -> "No dismissed detections" to "Dismissed false positives will appear here."
        ReviewFilter.ALL -> "No detections recorded" to "Run a live scan or Dataset Lab analysis to log defects."
    }
    Column(modifier = modifier.padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Text(title, color = Color(0xFF0B1F3A), fontSize = 16.sp, fontWeight = FontWeight.Bold)
        Spacer(Modifier.height(6.dp))
        Text(subtitle, color = Color(0xFF6B7280), fontSize = 13.sp, textAlign = TextAlign.Center)
        if (hasOptionalFilters) {
            Spacer(Modifier.height(14.dp))
            OutlinedButton(onClick = onClearOptionalFilters, shape = RoundedCornerShape(10.dp)) {
                Text("Clear filters", color = Color(0xFF0B1F3A), fontWeight = FontWeight.SemiBold)
            }
        }
    }
}
