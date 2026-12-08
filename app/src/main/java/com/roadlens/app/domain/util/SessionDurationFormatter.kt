package com.roadlens.app.domain.util

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Formats fleet scan session wall-clock durations and timestamps without changing video playback
 * formatting in [TimeFormatter].
 *
 * Note: persisted session duration represents wall-clock span (`endedAt - startedAt`) and
 * includes any paused intervals because Room does not store cumulative paused duration.
 * Strictly under 200 lines per project engineering rules.
 */
object SessionDurationFormatter {

    /**
     * Computes non-negative wall-clock session duration in milliseconds when [endedAtMs] is present.
     * Returns `null` when [endedAtMs] is null (incomplete session). Clamps negative clock skew to 0
     * and avoids signed 64-bit overflow when subtracting across opposite-sign timestamps.
     */
    fun computeDurationMs(startedAtMs: Long, endedAtMs: Long?): Long? {
        if (endedAtMs == null) return null
        if (endedAtMs <= startedAtMs) return 0L
        val diff = endedAtMs - startedAtMs
        return if (diff < 0L) Long.MAX_VALUE else diff
    }

    /**
     * Formats a duration in milliseconds using `Xs`, `Xm XXs`, or `Xh XXm XXs` with 64-bit arithmetic
     * to prevent integer overflow for multi-hour or extreme durations.
     */
    fun formatDuration(durationMs: Long): String {
        val safeMs = durationMs.coerceAtLeast(0L)
        val totalSeconds = safeMs / 1000L
        val hours = totalSeconds / 3600L
        val minutes = (totalSeconds % 3600L) / 60L
        val seconds = totalSeconds % 60L
        return when {
            hours > 0L -> String.format(Locale.US, "%dh %02dm %02ds", hours, minutes, seconds)
            minutes > 0L -> String.format(Locale.US, "%dm %02ds", minutes, seconds)
            else -> String.format(Locale.US, "%ds", seconds)
        }
    }

    fun formatSessionDuration(
        startedAtMs: Long,
        endedAtMs: Long?,
        status: String? = null
    ): String {
        val durationMs = computeDurationMs(startedAtMs, endedAtMs)
        if (durationMs != null) return formatDuration(durationMs)
        return if (status?.trim() == "COMPLETED") "N/A" else "In progress"
    }

    fun formatTimestamp(
        timestampMs: Long?,
        status: String? = null,
        isEndTimestamp: Boolean = false
    ): String {
        if (timestampMs == null || timestampMs <= 0L) {
            return if (isEndTimestamp && status?.trim() != "COMPLETED") "In progress" else "N/A"
        }
        return SimpleDateFormat("dd MMM yyyy, hh:mm a", Locale.getDefault()).format(Date(timestampMs))
    }
}
