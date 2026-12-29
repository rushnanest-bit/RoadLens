package com.roadlens.app.ui.viewmodel

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * Generation-scoped playback transport state for the dedicated Sample Demo player.
 */
data class SampleDemoPlaybackState(
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
    val isPlaying: Boolean = false,
    val isCompleted: Boolean = false,
    val isSeeking: Boolean = false,
    val pendingSeekMs: Long? = null,
    val seekRequestSeq: Long = 0L,
    val seekImmediate: Boolean = false,
    val seekHoldUntilElapsedMs: Long = 0L,
    val errorMessage: String? = null,
    val retryNonce: Int = 0
)

/**
 * Manages Sample Demo playback position, seek coalescing, and same-generation state retention
 * independently of the Android MediaPlayer instance.
 */
internal class SampleDemoPlaybackController(
    private val elapsedClockMs: () -> Long = { System.nanoTime() / 1_000_000L }
) {

    private val _state = MutableStateFlow(SampleDemoPlaybackState())
    val state: StateFlow<SampleDemoPlaybackState> = _state.asStateFlow()

    fun syncDuration(timelineDurationMs: Long) {
        if (timelineDurationMs <= 0L) return
        _state.update { cur ->
            val dur = maxOf(cur.durationMs, timelineDurationMs)
            cur.copy(durationMs = dur, positionMs = cur.positionMs.coerceIn(0L, dur))
        }
    }

    fun onPrepared(playerDurationMs: Long, timelineDurationMs: Long) {
        val resolved = maxOf(playerDurationMs, timelineDurationMs).coerceAtLeast(0L)
        _state.update { cur ->
            val clampedPos = cur.positionMs.coerceIn(0L, resolved)
            cur.copy(
                durationMs = resolved,
                positionMs = clampedPos,
                isCompleted = resolved > 0L && clampedPos >= resolved && !cur.isPlaying,
                errorMessage = null
            )
        }
    }

    fun togglePlayPause(timelineDurationMs: Long) {
        _state.update { cur ->
            val dur = maxOf(cur.durationMs, timelineDurationMs).coerceAtLeast(0L)
            if (cur.isCompleted || (dur > 0L && cur.positionMs >= dur)) {
                cur.copy(
                    durationMs = dur, positionMs = 0L, isPlaying = true, isCompleted = false,
                    isSeeking = false, pendingSeekMs = 0L, seekRequestSeq = cur.seekRequestSeq + 1L,
                    seekImmediate = true, seekHoldUntilElapsedMs = elapsedClockMs() + SEEK_HOLD_WINDOW_MS, errorMessage = null
                )
            } else {
                cur.copy(durationMs = dur, isPlaying = !cur.isPlaying, errorMessage = null)
            }
        }
    }

    fun replayFromStart(timelineDurationMs: Long) {
        _state.update { cur ->
            val dur = maxOf(cur.durationMs, timelineDurationMs).coerceAtLeast(0L)
            cur.copy(
                durationMs = dur, positionMs = 0L, isPlaying = true, isCompleted = false,
                isSeeking = false, pendingSeekMs = 0L, seekRequestSeq = cur.seekRequestSeq + 1L,
                seekImmediate = true, seekHoldUntilElapsedMs = elapsedClockMs() + SEEK_HOLD_WINDOW_MS, errorMessage = null
            )
        }
    }

    fun previewSeek(targetMs: Long, timelineDurationMs: Long) {
        _state.update { cur ->
            val dur = maxOf(cur.durationMs, timelineDurationMs).coerceAtLeast(0L)
            val clamped = targetMs.coerceIn(0L, dur)
            cur.copy(
                durationMs = dur, positionMs = clamped, isCompleted = dur > 0L && clamped >= dur,
                isSeeking = true, pendingSeekMs = clamped, seekRequestSeq = cur.seekRequestSeq + 1L,
                seekImmediate = false, seekHoldUntilElapsedMs = elapsedClockMs() + SEEK_HOLD_WINDOW_MS, errorMessage = null
            )
        }
    }

    fun commitSeek(targetMs: Long, timelineDurationMs: Long) {
        _state.update { cur ->
            val dur = maxOf(cur.durationMs, timelineDurationMs).coerceAtLeast(0L)
            val clamped = targetMs.coerceIn(0L, dur)
            cur.copy(
                durationMs = dur, positionMs = clamped, isCompleted = dur > 0L && clamped >= dur && !cur.isPlaying,
                isSeeking = false, pendingSeekMs = clamped, seekRequestSeq = cur.seekRequestSeq + 1L,
                seekImmediate = true, seekHoldUntilElapsedMs = elapsedClockMs() + SEEK_HOLD_WINDOW_MS, errorMessage = null
            )
        }
    }

    fun commitPendingSeek(timelineDurationMs: Long) {
        _state.update { cur ->
            val dur = maxOf(cur.durationMs, timelineDurationMs).coerceAtLeast(0L)
            val target = (cur.pendingSeekMs ?: cur.positionMs).coerceIn(0L, dur)
            cur.copy(
                durationMs = dur, positionMs = target, isCompleted = dur > 0L && target >= dur && !cur.isPlaying,
                isSeeking = false, pendingSeekMs = target, seekRequestSeq = cur.seekRequestSeq + 1L,
                seekImmediate = true, seekHoldUntilElapsedMs = elapsedClockMs() + SEEK_HOLD_WINDOW_MS, errorMessage = null
            )
        }
    }

    fun stepBy(deltaMs: Long, timelineDurationMs: Long) = commitSeek(_state.value.positionMs + deltaMs, timelineDurationMs)

    fun onPositionTick(positionMs: Long, playerIsPlaying: Boolean) {
        val now = elapsedClockMs()
        _state.update { cur ->
            if (cur.isSeeking) return@update cur
            if (cur.pendingSeekMs != null && now < cur.seekHoldUntilElapsedMs) return@update cur
            val dur = cur.durationMs.coerceAtLeast(positionMs)
            val clamped = positionMs.coerceIn(0L, dur)
            cur.copy(positionMs = clamped, durationMs = dur, isPlaying = playerIsPlaying, pendingSeekMs = null, seekHoldUntilElapsedMs = 0L)
        }
    }

    fun onSeekCompleted(actualPositionMs: Long) {
        _state.update { cur ->
            val dur = cur.durationMs.coerceAtLeast(actualPositionMs)
            val clamped = actualPositionMs.coerceIn(0L, dur)
            cur.copy(
                positionMs = clamped, durationMs = dur, isSeeking = false, pendingSeekMs = null,
                seekHoldUntilElapsedMs = 0L, isCompleted = dur > 0L && clamped >= dur && !cur.isPlaying
            )
        }
    }

    fun onPlaybackCompleted(durationMs: Long) {
        _state.update { cur ->
            val dur = maxOf(cur.durationMs, durationMs).coerceAtLeast(0L)
            cur.copy(
                positionMs = dur, durationMs = dur, isPlaying = false, isCompleted = true,
                isSeeking = false, pendingSeekMs = null, seekHoldUntilElapsedMs = 0L
            )
        }
    }

    fun onPlaybackError(message: String) {
        _state.update { it.copy(isPlaying = false, isSeeking = false, pendingSeekMs = null, errorMessage = message) }
    }

    fun retryPlayback() {
        _state.update { it.copy(errorMessage = null, isPlaying = false, retryNonce = it.retryNonce + 1) }
    }

    fun onPlayerDisposed(lastPositionMs: Long?) {
        _state.update { cur ->
            val keepControllerPos = cur.isSeeking || cur.pendingSeekMs != null || lastPositionMs == null
            val resolved = if (keepControllerPos) cur.positionMs else lastPositionMs
            val dur = cur.durationMs.coerceAtLeast(resolved).coerceAtLeast(0L)
            val clamped = resolved.coerceIn(0L, dur)
            cur.copy(
                positionMs = clamped,
                durationMs = dur,
                isPlaying = false,
                isSeeking = false,
                pendingSeekMs = null,
                seekHoldUntilElapsedMs = 0L
            )
        }
    }

    fun reset() { _state.value = SampleDemoPlaybackState() }

    private companion object {
        const val SEEK_HOLD_WINDOW_MS = 400L
    }
}
