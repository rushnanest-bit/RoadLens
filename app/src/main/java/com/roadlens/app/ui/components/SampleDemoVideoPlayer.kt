package com.roadlens.app.ui.components

import android.annotation.SuppressLint
import android.graphics.SurfaceTexture
import android.media.MediaPlayer
import android.view.Surface
import android.view.TextureView
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.roadlens.app.data.demo.DemoVideoAnalysisTimeline
import com.roadlens.app.ui.viewmodel.SampleDemoPlaybackState
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive

/**
 * Dependency-free visible Sample Demo player backed by [MediaPlayer], [TextureView],
 * [android.content.res.AssetFileDescriptor], and [SampleDemoOverlayCanvas].
 */
@Composable
fun SampleDemoVideoPlayer(
    timeline: DemoVideoAnalysisTimeline,
    playbackState: SampleDemoPlaybackState,
    onPrepared: (durationMs: Long) -> Unit,
    onPositionTick: (positionMs: Long, isPlaying: Boolean) -> Unit,
    onSeekCompleted: (positionMs: Long) -> Unit,
    onPlaybackCompleted: (durationMs: Long) -> Unit,
    onPlaybackError: (String) -> Unit,
    onDisposePlayer: (lastPositionMs: Long?) -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    var mediaPlayer by remember { mutableStateOf<MediaPlayer?>(null) }
    var activeSurface by remember { mutableStateOf<Surface?>(null) }
    var isPrepared by remember { mutableStateOf(false) }
    var videoAspectRatio by remember(timeline) {
        val ratio = if (timeline.videoWidth > 0 && timeline.videoHeight > 0) {
            timeline.videoWidth.toFloat() / timeline.videoHeight.toFloat()
        } else 16f / 9f
        mutableFloatStateOf(ratio)
    }

    val latestState by rememberUpdatedState(playbackState)
    val latestOnPrepared by rememberUpdatedState(onPrepared)
    val latestOnTick by rememberUpdatedState(onPositionTick)
    val latestOnSeekCompleted by rememberUpdatedState(onSeekCompleted)
    val latestOnCompleted by rememberUpdatedState(onPlaybackCompleted)
    val latestOnError by rememberUpdatedState(onPlaybackError)
    val latestOnDispose by rememberUpdatedState(onDisposePlayer)

    LaunchedEffect(activeSurface, playbackState.retryNonce) {
        releaseSamplePlayerSafely(mediaPlayer)
        mediaPlayer = null
        isPrepared = false
        val surface = activeSurface ?: return@LaunchedEffect

        prepareSampleDemoMediaPlayer(
            context = context,
            surface = surface,
            fallbackDurationMs = timeline.durationMs,
            initialPositionMs = latestState.positionMs,
            autoStart = latestState.isPlaying,
            hasPendingSeek = { latestState.isSeeking || latestState.pendingSeekMs != null },
            onPlayerCreated = { mediaPlayer = it },
            isCurrentPlayer = { it === mediaPlayer },
            onVideoSize = { w, h -> videoAspectRatio = w.toFloat() / h.toFloat() },
            onPreparedReady = { _, dur ->
                isPrepared = true
                latestOnPrepared(dur)
            },
            onSeekCompleted = { _, pos -> latestOnSeekCompleted(pos) },
            onPlaybackCompleted = { dur -> latestOnCompleted(dur) },
            onPlaybackError = { p, msg ->
                isPrepared = false
                if (mediaPlayer === p) mediaPlayer = null
                latestOnError(msg)
            }
        )
    }

    LaunchedEffect(mediaPlayer, isPrepared, playbackState.isPlaying) {
        val player = mediaPlayer ?: return@LaunchedEffect
        if (!isPrepared) return@LaunchedEffect
        runCatching {
            if (playbackState.isPlaying && !player.isPlaying) player.start()
            else if (!playbackState.isPlaying && player.isPlaying) player.pause()
        }.onFailure { failure ->
            latestOnError(failure.message?.takeIf { it.isNotBlank() } ?: "Playback control failed.")
        }
        while (isActive && isPrepared && playbackState.isPlaying) {
            val pos = runCatching { player.currentPosition.toLong() }.getOrNull()
            val playing = runCatching { player.isPlaying }.getOrDefault(false)
            if (pos != null) latestOnTick(pos, playing)
            delay(40L)
        }
    }

    LaunchedEffect(mediaPlayer, isPrepared, playbackState.seekRequestSeq) {
        val player = mediaPlayer ?: return@LaunchedEffect
        if (!isPrepared) return@LaunchedEffect
        val targetMs = playbackState.pendingSeekMs ?: return@LaunchedEffect
        if (!playbackState.seekImmediate) delay(80L)
        if (!isActive || !isPrepared) return@LaunchedEffect
        seekSamplePlayerExact(player, targetMs).onFailure { failure ->
            latestOnError(failure.message?.takeIf { it.isNotBlank() } ?: "Failed to seek sample video.")
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            val snapshot = latestState
            val canReadPlayerPos = isPrepared && !snapshot.isSeeking && snapshot.pendingSeekMs == null
            val lastPos = if (canReadPlayerPos) runCatching { mediaPlayer?.currentPosition?.toLong() }.getOrNull() else null
            releaseSamplePlayerSafely(mediaPlayer)
            mediaPlayer = null
            isPrepared = false
            activeSurface?.release()
            activeSurface = null
            latestOnDispose(lastPos)
        }
    }

    val activeFrame = timeline.frameAt(playbackState.positionMs)
    val overlayDetections = activeFrame?.detections.orEmpty()
    val overlayW = activeFrame?.imageWidth?.takeIf { it > 0 } ?: timeline.videoWidth
    val overlayH = activeFrame?.imageHeight?.takeIf { it > 0 } ?: timeline.videoHeight

    BoxWithConstraints(
        modifier = modifier.fillMaxWidth().height(260.dp).clip(RoundedCornerShape(16.dp))
            .background(Color(0xFF0F172A)).testTag("sample_demo_video_viewport"),
        contentAlignment = Alignment.Center
    ) {
        val containerRatio = if (maxHeight.value > 0f) maxWidth.value / maxHeight.value else 16f / 9f
        val safeAspect = videoAspectRatio.takeIf { it > 0f } ?: (16f / 9f)
        val mediaModifier = if (containerRatio > safeAspect) {
            Modifier.fillMaxHeight().aspectRatio(safeAspect, matchHeightConstraintsFirst = true)
        } else {
            Modifier.fillMaxWidth().aspectRatio(safeAspect, matchHeightConstraintsFirst = false)
        }
        Box(modifier = mediaModifier.testTag("sample_demo_video_frame_box")) {
            AndroidView(
                factory = { ctx ->
                    TextureView(ctx).apply {
                        surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                            @SuppressLint("Recycle")
                            override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) {
                                activeSurface?.release()
                                activeSurface = Surface(st)
                            }
                            override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) = Unit
                            override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                                runCatching { mediaPlayer?.setSurface(null) }
                                activeSurface?.release()
                                activeSurface = null
                                return true
                            }
                            override fun onSurfaceTextureUpdated(st: SurfaceTexture) = Unit
                        }
                    }
                },
                modifier = Modifier.fillMaxSize()
            )
            SampleDemoOverlayCanvas(overlayDetections, overlayW, overlayH, Modifier.fillMaxSize())
        }
    }
}
