package com.roadlens.app.ui.components

import android.content.Context
import android.media.MediaPlayer
import android.view.Surface
import com.roadlens.app.ui.viewmodel.DemoVideoReplayViewModel
import java.util.concurrent.atomic.AtomicInteger

internal val sampleDemoPlayerCreateCountForTesting = AtomicInteger(0)

internal fun prepareSampleDemoMediaPlayer(
    context: Context,
    surface: Surface,
    fallbackDurationMs: Long,
    initialPositionMs: Long,
    autoStart: Boolean,
    hasPendingSeek: () -> Boolean = { false },
    onPlayerCreated: (MediaPlayer) -> Unit,
    isCurrentPlayer: (MediaPlayer) -> Boolean,
    onVideoSize: (width: Int, height: Int) -> Unit,
    onPreparedReady: (MediaPlayer, durationMs: Long) -> Unit,
    onSeekCompleted: (MediaPlayer, positionMs: Long) -> Unit,
    onPlaybackCompleted: (durationMs: Long) -> Unit,
    onPlaybackError: (MediaPlayer, message: String) -> Unit
): MediaPlayer {
    val player = MediaPlayer()
    sampleDemoPlayerCreateCountForTesting.incrementAndGet()
    onPlayerCreated(player)
    runCatching {
        context.assets.openFd(DemoVideoReplayViewModel.SAMPLE_DEMO_ASSET_PATH).use { afd ->
            player.setDataSource(afd.fileDescriptor, afd.startOffset, afd.length)
        }
        player.setSurface(surface)
        player.setVideoScalingMode(MediaPlayer.VIDEO_SCALING_MODE_SCALE_TO_FIT)
        player.isLooping = false
        player.setOnVideoSizeChangedListener { _, w, h -> if (w > 0 && h > 0) onVideoSize(w, h) }
        player.setOnPreparedListener { p ->
            if (!isCurrentPlayer(p)) return@setOnPreparedListener
            if (p.videoWidth > 0 && p.videoHeight > 0) onVideoSize(p.videoWidth, p.videoHeight)
            val dur = p.duration.toLong().coerceAtLeast(fallbackDurationMs)
            val restoreMs = initialPositionMs.coerceIn(0L, dur)
            if (restoreMs > 0L && !hasPendingSeek()) {
                seekSamplePlayerExact(p, restoreMs)
            }
            if (autoStart) runCatching { p.start() }
            onPreparedReady(p, dur)
        }
        player.setOnSeekCompleteListener { p ->
            if (!isCurrentPlayer(p)) return@setOnSeekCompleteListener
            val pos = runCatching { p.currentPosition.toLong() }.getOrNull() ?: return@setOnSeekCompleteListener
            onSeekCompleted(p, pos)
        }
        player.setOnCompletionListener { p ->
            if (!isCurrentPlayer(p)) return@setOnCompletionListener
            val dur = runCatching { p.duration.toLong() }.getOrDefault(fallbackDurationMs).coerceAtLeast(fallbackDurationMs)
            onPlaybackCompleted(dur)
        }
        player.setOnErrorListener { p, what, extra ->
            if (!isCurrentPlayer(p)) return@setOnErrorListener true
            releaseSamplePlayerSafely(p)
            onPlaybackError(p, "Unable to play sample video (error $what/$extra).")
            true
        }
        player.prepareAsync()
    }.onFailure { failure ->
        releaseSamplePlayerSafely(player)
        onPlaybackError(player, failure.message?.takeIf { it.isNotBlank() } ?: "Unable to open bundled sample video.")
    }
    return player
}

internal fun seekSamplePlayerExact(player: MediaPlayer, targetMs: Long): Result<Unit> = runCatching {
    player.seekTo(targetMs.coerceAtLeast(0L), MediaPlayer.SEEK_CLOSEST)
}

internal fun releaseSamplePlayerSafely(player: MediaPlayer?) {
    if (player == null) return
    runCatching { if (player.isPlaying) player.stop() }
    runCatching { player.reset() }
    runCatching { player.release() }
}
