package com.roadlens.app.domain.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Unit tests for [SessionDurationFormatter] wall-clock duration and timestamp formatting.
 * Strictly under 200 lines per project engineering rules.
 */
class SessionDurationFormatterTest {

    @Test
    fun formatDuration_zeroAndSubSecond_returnsZeroSeconds() {
        assertEquals("0s", SessionDurationFormatter.formatDuration(0L))
        assertEquals("0s", SessionDurationFormatter.formatDuration(999L))
    }

    @Test
    fun formatDuration_secondsAndMinutes_formatsClearly() {
        assertEquals("45s", SessionDurationFormatter.formatDuration(45_000L))
        assertEquals("1m 05s", SessionDurationFormatter.formatDuration(65_000L))
        assertEquals("59m 59s", SessionDurationFormatter.formatDuration(3_599_000L))
    }

    @Test
    fun formatDuration_multiHour_formatsWithHoursMinutesSeconds() {
        assertEquals("1h 01m 01s", SessionDurationFormatter.formatDuration(3_661_000L))
        assertEquals("10h 00m 00s", SessionDurationFormatter.formatDuration(36_000_000L))
        assertEquals("30h 05m 09s", SessionDurationFormatter.formatDuration((30L * 3600L + 5L * 60L + 9L) * 1000L))
    }

    @Test
    fun formatDuration_negativeDuration_clampsToZero() {
        assertEquals("0s", SessionDurationFormatter.formatDuration(-1L))
        assertEquals("0s", SessionDurationFormatter.formatDuration(Long.MIN_VALUE))
    }

    @Test
    fun formatDuration_largeDuration_doesNotOverflowInt() {
        val thirtyDaysMs = 30L * 24L * 3600L * 1000L
        assertEquals("720h 00m 00s", SessionDurationFormatter.formatDuration(thirtyDaysMs))
        assertEquals("2562047788015h 12m 55s", SessionDurationFormatter.formatDuration(Long.MAX_VALUE))
    }

    @Test
    fun computeDurationMs_handlesCompletedNegativeSkewOverflowAndIncomplete() {
        assertNull(SessionDurationFormatter.computeDurationMs(1000L, null))
        assertEquals(0L, SessionDurationFormatter.computeDurationMs(5000L, 5000L))
        assertEquals(0L, SessionDurationFormatter.computeDurationMs(5000L, 3000L))
        assertEquals(125_000L, SessionDurationFormatter.computeDurationMs(10_000L, 135_000L))
        assertEquals(Long.MAX_VALUE, SessionDurationFormatter.computeDurationMs(-100L, Long.MAX_VALUE))
    }

    @Test
    fun formatSessionDuration_distinguishesCompletedIncompleteAndMissingEnd() {
        assertEquals("2m 05s", SessionDurationFormatter.formatSessionDuration(10_000L, 135_000L, "COMPLETED"))
        assertEquals("In progress", SessionDurationFormatter.formatSessionDuration(10_000L, null, "ACTIVE"))
        assertEquals("In progress", SessionDurationFormatter.formatSessionDuration(10_000L, null, "PAUSED"))
        assertEquals("N/A", SessionDurationFormatter.formatSessionDuration(10_000L, null, "COMPLETED"))
    }

    @Test
    fun formatTimestamp_handlesValidMissingAndIncompleteEnd() {
        assertEquals("N/A", SessionDurationFormatter.formatTimestamp(0L, "COMPLETED"))
        assertEquals("N/A", SessionDurationFormatter.formatTimestamp(-50L, "COMPLETED"))
        assertEquals("N/A", SessionDurationFormatter.formatTimestamp(null, "COMPLETED", isEndTimestamp = true))
        assertEquals("In progress", SessionDurationFormatter.formatTimestamp(null, "ACTIVE", isEndTimestamp = true))
        val formatted = SessionDurationFormatter.formatTimestamp(1_700_000_000_000L, "COMPLETED")
        assertEquals(false, formatted == "N/A" || formatted == "In progress")
    }
}
