package com.roadlens.app.ui.screens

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
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.roadlens.app.data.demo.DemoVideoAnalysisTimeline
import com.roadlens.app.data.demo.DemoVideoReplayState
import com.roadlens.app.ui.components.SampleDemoPlaybackControls
import com.roadlens.app.ui.components.SampleDemoVideoPlayer
import com.roadlens.app.ui.viewmodel.DemoVideoReplayViewModel
import com.roadlens.app.ui.viewmodel.SampleDemoPlaybackState

@Composable
fun DemoVideoReplayScreen(
    viewModel: DemoVideoReplayViewModel,
    onBackToDemoWorkflow: () -> Unit,
    modifier: Modifier = Modifier
) {
    val replayState by viewModel.replayState.collectAsState()
    val timeline by viewModel.analysisTimeline.collectAsState()
    val playbackState by viewModel.playbackState.collectAsState()
    val isLaunchInFlight by viewModel.isLaunchInFlight.collectAsState()
    val controller = viewModel.playbackController
    val isRunning = replayState is DemoVideoReplayState.Running
    val actionsLocked = isRunning || isLaunchInFlight

    LaunchedEffect(timeline) {
        timeline?.let { controller.syncDuration(it.durationMs) }
    }

    Surface(modifier = modifier.fillMaxSize(), color = Color(0xFFF8FAFC)) {
        Column(
            modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState())
                .padding(start = 20.dp, top = 20.dp, end = 20.dp, bottom = 88.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Text("DEMO MODE · SAMPLE VIDEO", style = MaterialTheme.typography.labelLarge, color = Color(0xFF0E7777))
            Text("Sample Demo", style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold, color = Color(0xFF0B1F3A))
            Text(
                "Bundled sample video with synchronized YOLO11n defect overlays.",
                color = Color(0xFF475569),
                style = MaterialTheme.typography.bodyMedium
            )

            val completed = replayState as? DemoVideoReplayState.Completed
            val activeTimeline = timeline
            if (completed != null && activeTimeline != null) {
                SampleDemoPlayerSection(
                    timeline = activeTimeline,
                    playbackState = playbackState,
                    completed = completed,
                    viewModel = viewModel
                )
            } else {
                SampleDemoAnalysisCard(
                    state = replayState,
                    actionsLocked = actionsLocked,
                    onStartOrRetry = { viewModel.startSampleDemoReplay() },
                    onCancel = { viewModel.cancelReplay() }
                )
            }

            Spacer(Modifier.height(4.dp))
            OutlinedButton(onClick = onBackToDemoWorkflow, modifier = Modifier.fillMaxWidth()) {
                Text("Back to Demo workflow")
            }
        }
    }
}

@Composable
private fun SampleDemoPlayerSection(
    timeline: DemoVideoAnalysisTimeline,
    playbackState: SampleDemoPlaybackState,
    completed: DemoVideoReplayState.Completed,
    viewModel: DemoVideoReplayViewModel
) {
    val controller = viewModel.playbackController
    val activeDetections = timeline.detectionsAt(playbackState.positionMs)

    SampleDemoVideoPlayer(
        timeline = timeline,
        playbackState = playbackState,
        onPrepared = { dur -> controller.onPrepared(dur, timeline.durationMs) },
        onPositionTick = { pos, playing -> controller.onPositionTick(pos, playing) },
        onSeekCompleted = { pos -> controller.onSeekCompleted(pos) },
        onPlaybackCompleted = { dur -> controller.onPlaybackCompleted(dur) },
        onPlaybackError = { msg -> controller.onPlaybackError(msg) },
        onDisposePlayer = { lastPos -> controller.onPlayerDisposed(lastPos) }
    )

    playbackState.errorMessage?.let { errorMsg ->
        Surface(color = Color(0xFFFEF2F2), shape = RoundedCornerShape(14.dp), modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Playback error", fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.error)
                Text(errorMsg, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                Button(onClick = { controller.retryPlayback() }) { Text("Retry playback") }
            }
        }
    }

    SampleDemoPlaybackControls(
        playbackState = playbackState,
        activeDetections = activeDetections,
        totalPersistedDetections = completed.detectionsPersisted,
        onTogglePlayPause = { controller.togglePlayPause(timeline.durationMs) },
        onPreviewSeek = { target -> controller.previewSeek(target, timeline.durationMs) },
        onCommitSeek = { controller.commitPendingSeek(timeline.durationMs) },
        onStepBackward = { controller.stepBy(-3_000L, timeline.durationMs) },
        onStepForward = { controller.stepBy(3_000L, timeline.durationMs) },
        onReplayFromStart = { controller.replayFromStart(timeline.durationMs) }
    )
}

@Composable
private fun SampleDemoAnalysisCard(
    state: DemoVideoReplayState,
    actionsLocked: Boolean,
    onStartOrRetry: () -> Unit,
    onCancel: () -> Unit
) {
    val brandNavy = Color(0xFF0B1F3A)
    Surface(color = Color.White, shape = RoundedCornerShape(16.dp), modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("Source: ${DemoVideoReplayViewModel.SAMPLE_DEMO_SOURCE_LABEL}", color = Color(0xFF475569), style = MaterialTheme.typography.bodySmall)
            when (state) {
                DemoVideoReplayState.Idle -> {
                    Text("Preparing Sample Demo", fontWeight = FontWeight.SemiBold, color = brandNavy)
                    Text("Run YOLO11n pre-analysis on the bundled road sample before playback.", color = Color(0xFF475569))
                    Button(
                        onClick = onStartOrRetry,
                        enabled = !actionsLocked,
                        colors = ButtonDefaults.buttonColors(containerColor = brandNavy, contentColor = Color.White)
                    ) { Text("Play Sample Demo") }
                }
                is DemoVideoReplayState.Running -> {
                    Text("Analyzing ${state.sourceLabel}", fontWeight = FontWeight.SemiBold, color = brandNavy)
                    LinearProgressIndicator(progress = { state.progressFraction }, modifier = Modifier.fillMaxWidth())
                    Text("Frames: ${state.processedFrames} / ${state.totalFrames}")
                    Text("Detections: ${state.detectionsPersisted}")
                    OutlinedButton(onClick = onCancel) { Text("Cancel analysis") }
                }
                is DemoVideoReplayState.Completed -> {
                    Text("Analysis complete, loading player…", fontWeight = FontWeight.SemiBold, color = brandNavy)
                    Button(onClick = onStartOrRetry, enabled = !actionsLocked) { Text("Reload Sample Demo") }
                }
                is DemoVideoReplayState.Cancelled -> {
                    Text("Analysis cancelled: ${state.sourceLabel}", fontWeight = FontWeight.SemiBold, color = brandNavy)
                    Text(state.reason, color = Color(0xFF475569))
                    Text("Frames: ${state.processedFrames} / ${state.totalFrames}")
                    Button(onClick = onStartOrRetry, enabled = !actionsLocked) { Text("Retry Sample Demo") }
                }
                is DemoVideoReplayState.Failed -> {
                    Text("Analysis failed: ${state.sourceLabel}", fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.error)
                    Text(state.message, color = MaterialTheme.colorScheme.error)
                    if (state.totalFrames > 0 || state.processedFrames > 0) {
                        Text("Frames: ${state.processedFrames} / ${state.totalFrames}")
                    }
                    Button(onClick = onStartOrRetry, enabled = !actionsLocked) { Text("Retry Sample Demo") }
                }
            }
        }
    }
}
