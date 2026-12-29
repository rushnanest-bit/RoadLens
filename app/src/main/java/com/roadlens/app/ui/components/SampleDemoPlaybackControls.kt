package com.roadlens.app.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.roadlens.app.domain.model.RoadDetection
import com.roadlens.app.domain.util.TimeFormatter
import com.roadlens.app.ui.viewmodel.SampleDemoPlaybackState

/**
 * Transport controls, seek slider, and current-frame detection badge for Sample Demo playback.
 */
@Composable
fun SampleDemoPlaybackControls(
    playbackState: SampleDemoPlaybackState,
    activeDetections: List<RoadDetection>,
    totalPersistedDetections: Int,
    onTogglePlayPause: () -> Unit,
    onPreviewSeek: (Long) -> Unit,
    onCommitSeek: () -> Unit,
    onStepBackward: () -> Unit,
    onStepForward: () -> Unit,
    onReplayFromStart: () -> Unit,
    modifier: Modifier = Modifier
) {
    val brandNavy = Color(0xFF0B1F3A)
    val brandTeal = Color(0xFF0EA5A4)
    val effectiveDuration = playbackState.durationMs.coerceAtLeast(1L)
    val sliderPos = playbackState.positionMs.coerceIn(0L, effectiveDuration).toFloat()
    val isAtEnd = playbackState.isCompleted || (playbackState.durationMs > 0L && playbackState.positionMs >= playbackState.durationMs)

    Surface(color = Color.White, shape = RoundedCornerShape(16.dp), modifier = modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(TimeFormatter.formatMmSs(playbackState.positionMs), fontSize = 12.sp, color = Color(0xFF475569))
                Slider(
                    value = sliderPos,
                    onValueChange = { onPreviewSeek(it.toLong()) },
                    onValueChangeFinished = onCommitSeek,
                    valueRange = 0f..effectiveDuration.toFloat(),
                    modifier = Modifier.weight(1f).padding(horizontal = 8.dp).testTag("sample_demo_seek_slider"),
                    colors = SliderDefaults.colors(thumbColor = brandNavy, activeTrackColor = brandTeal)
                )
                Text(TimeFormatter.formatMmSs(playbackState.durationMs), fontSize = 12.sp, color = Color(0xFF475569))
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
                verticalAlignment = Alignment.CenterVertically
            ) {
                OutlinedButton(onClick = onStepBackward) { Text("-3s") }
                Button(
                    onClick = onTogglePlayPause,
                    colors = ButtonDefaults.buttonColors(containerColor = brandNavy, contentColor = Color.White)
                ) {
                    val primaryLabel = when {
                        isAtEnd -> "Replay"
                        playbackState.isPlaying -> "Pause"
                        else -> "Play"
                    }
                    Text(primaryLabel, fontWeight = FontWeight.SemiBold)
                }
                OutlinedButton(onClick = onStepForward) { Text("+3s") }
                if (!isAtEnd && playbackState.positionMs > 0L) {
                    OutlinedButton(onClick = onReplayFromStart) { Text("Restart") }
                }
            }

            Spacer(Modifier.height(2.dp))
            val frameSummary = if (activeDetections.isEmpty()) {
                "No defects in current frame"
            } else {
                val labels = activeDetections.joinToString(", ") { it.className }
                "Frame detections (${activeDetections.size}): $labels"
            }
            Text(frameSummary, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium, color = brandNavy)
            Text(
                "Persisted Demo events: $totalPersistedDetections",
                style = MaterialTheme.typography.bodySmall,
                color = Color(0xFF64748B)
            )
        }
    }
}
