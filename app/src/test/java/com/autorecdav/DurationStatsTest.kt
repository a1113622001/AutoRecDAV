package com.autorecdav

import com.autorecdav.util.FormatUtils
import org.junit.Assert.assertEquals
import org.junit.Test

class DurationStatsTest {

    @Test
    fun computeLiveElapsedSec_handlesStatesAndClockRollback() {
        assertEquals(
            0L,
            FormatUtils.computeLiveElapsedSec(
                isRecordingNow = false,
                chunkStartMs = 1_000L,
                fallbackElapsedSec = 42L,
                nowMs = 10_000L
            )
        )
        assertEquals(
            15L,
            FormatUtils.computeLiveElapsedSec(
                isRecordingNow = true,
                chunkStartMs = 10_000L,
                fallbackElapsedSec = 5L,
                nowMs = 25_999L
            )
        )
        assertEquals(
            0L,
            FormatUtils.computeLiveElapsedSec(
                isRecordingNow = true,
                chunkStartMs = 50_000L,
                fallbackElapsedSec = 10L,
                nowMs = 40_000L
            )
        )
        assertEquals(
            12L,
            FormatUtils.computeLiveElapsedSec(
                isRecordingNow = true,
                chunkStartMs = 0L,
                fallbackElapsedSec = 12L,
                nowMs = 40_000L
            )
        )
    }

    @Test
    fun computeCumulativeRecordedSec_noDoubleCountAcrossChunkRotation() {
        // Chunk 1 recording for 1800s (completed=0)
        assertEquals(
            1800L,
            FormatUtils.computeCumulativeRecordedSec(
                completedSec = 0L,
                isRecordingNow = true,
                chunkStartMs = 0L,
                fallbackElapsedSec = 1800L
            )
        )
        // Chunk 1 sealed (completed=1800), Chunk 2 starts at t=1_800_000, now=1_801_000
        assertEquals(
            1801L,
            FormatUtils.computeCumulativeRecordedSec(
                completedSec = 1800L,
                isRecordingNow = true,
                chunkStartMs = 1_800_000L,
                fallbackElapsedSec = 0L,
                nowMs = 1_801_000L
            )
        )
        // Paused during call (completed=1800, not recording)
        assertEquals(
            1800L,
            FormatUtils.computeCumulativeRecordedSec(
                completedSec = 1800L,
                isRecordingNow = false,
                chunkStartMs = 1_800_000L,
                fallbackElapsedSec = 99L,
                nowMs = 2_000_000L
            )
        )
        // Negative completed clamped safely
        assertEquals(
            5L,
            FormatUtils.computeCumulativeRecordedSec(
                completedSec = -10L,
                isRecordingNow = true,
                chunkStartMs = 1_000L,
                nowMs = 6_000L
            )
        )
    }

    @Test
    fun formatDuration_formatsLongCumulativeDurations() {
        assertEquals("00:00", FormatUtils.formatDuration(0L))
        assertEquals("05:09", FormatUtils.formatDuration(309L))
        assertEquals("01:02:03", FormatUtils.formatDuration(3723L))
        assertEquals("25:01:05", FormatUtils.formatDuration(90065L))
    }
}
