package com.roadlens.app.data.demo

import com.roadlens.app.domain.model.RoadDetection
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DemoVideoAnalysisTimelineTest {

    @Test
    fun frameAt_supportsInitialSampleHoldEmptyClear_andForwardBackwardSeek() {
        val timeline = DemoVideoAnalysisTimeline(
            source = DemoVideoSource.BundledAsset("Demo/sample_video.mp4"),
            generationId = 2L,
            sampleIntervalMs = 1_000L,
            durationMs = 4_000L,
            videoWidth = 1280,
            videoHeight = 720,
            frames = listOf(
                SampledVideoFrameDetections(0L, 960, 540, listOf(pothole("d0"))),
                SampledVideoFrameDetections(1_000L, 960, 540, emptyList()),
                SampledVideoFrameDetections(2_000L, 960, 540, listOf(pothole("d2a"), pothole("d2b"))),
                SampledVideoFrameDetections(3_000L, 960, 540, emptyList())
            )
        )

        // Position 0 and negative clamp resolve initial frame
        assertEquals(listOf("d0"), timeline.detectionsAt(0L).map { it.className })
        assertEquals(listOf("d0"), timeline.detectionsAt(-500L).map { it.className })

        // Sample-and-hold within 1_000ms interval
        assertEquals(listOf("d0"), timeline.detectionsAt(999L).map { it.className })

        // Empty detection frame at 1_000ms clears previous boxes
        assertNotNull(timeline.frameAt(1_000L))
        assertTrue(timeline.detectionsAt(1_000L).isEmpty())
        assertTrue(timeline.detectionsAt(1_750L).isEmpty())

        // Forward seek updates immediately
        assertEquals(listOf("d2a", "d2b"), timeline.detectionsAt(2_400L).map { it.className })

        // Backward seek updates immediately
        assertEquals(listOf("d0"), timeline.detectionsAt(450L).map { it.className })

        // Clamped out-of-range duration resolves final tail bucket cleanly
        assertTrue(timeline.detectionsAt(99_000L).isEmpty())
    }

    @Test
    fun frameAt_missingDecodedFrameGapClearsStaleDetectionsInsteadOfHoldingIndefinitely() {
        // Frame at 1_000ms failed to decode, leaving a missing-frame gap [1_000, 2_000)
        // and final frame at 3_000ms failed to decode, leaving a gap [3_000, 4_000].
        val timeline = DemoVideoAnalysisTimeline(
            source = DemoVideoSource.BundledAsset("Demo/sample_video.mp4"),
            generationId = 3L,
            sampleIntervalMs = 1_000L,
            durationMs = 4_000L,
            videoWidth = 960,
            videoHeight = 540,
            frames = listOf(
                SampledVideoFrameDetections(0L, 960, 540, listOf(pothole("d0"))),
                SampledVideoFrameDetections(2_000L, 960, 540, listOf(pothole("d2")))
            )
        )

        assertEquals(listOf("d0"), timeline.detectionsAt(500L).map { it.className })
        assertNull(timeline.frameAt(1_000L))
        assertTrue(timeline.detectionsAt(1_500L).isEmpty())
        assertEquals(listOf("d2"), timeline.detectionsAt(2_500L).map { it.className })
        assertNull(timeline.frameAt(3_500L))
        assertNull(timeline.frameAt(4_000L))
        assertTrue(timeline.detectionsAt(4_000L).isEmpty())
    }

    @Test
    fun frameAt_handlesEmptyTimeline_andFinalTailBoundaryExactMatch() {
        val emptyTimeline = DemoVideoAnalysisTimeline(
            source = DemoVideoSource.BundledAsset("Demo/sample_video.mp4"),
            generationId = 2L,
            sampleIntervalMs = 1_000L,
            durationMs = 3_000L,
            videoWidth = 960,
            videoHeight = 540,
            frames = emptyList()
        )
        assertNull(emptyTimeline.frameAt(0L))
        assertTrue(emptyTimeline.detectionsAt(1_000L).isEmpty())

        val validTail = DemoVideoAnalysisTimeline(
            source = DemoVideoSource.BundledAsset("Demo/sample_video.mp4"),
            generationId = 2L,
            sampleIntervalMs = 1_000L,
            durationMs = 3_000L,
            videoWidth = 960,
            videoHeight = 540,
            frames = listOf(
                SampledVideoFrameDetections(0L, 960, 540, emptyList()),
                SampledVideoFrameDetections(1_000L, 960, 540, emptyList()),
                SampledVideoFrameDetections(2_000L, 960, 540, listOf(pothole("tail")))
            )
        )
        assertEquals(listOf("tail"), validTail.detectionsAt(3_000L).map { it.className })
    }

    @Test
    fun build_resolvesUprightDimensionsFromRotatedMetadata_andSortsFrames() {
        val built = DemoVideoAnalysisTimeline.build(
            source = DemoVideoSource.BundledAsset("Demo/sample_video.mp4"),
            generationId = 5L,
            sampleIntervalMs = 1_000L,
            metadata = DemoVideoMetadata(durationMs = 2_000L, width = 1280, height = 720, rotationDegrees = 90),
            frames = listOf(
                SampledVideoFrameDetections(1_000L, 540, 960, emptyList()),
                SampledVideoFrameDetections(0L, 540, 960, listOf(pothole("p0")))
            )
        )

        assertEquals(720, built.videoWidth)
        assertEquals(1280, built.videoHeight)
        assertEquals(listOf(0L, 1_000L), built.frames.map { it.timestampMs })
    }

    private fun pothole(label: String) = RoadDetection(
        classIndex = 3,
        className = label,
        confidence = 0.85f,
        left = 100f,
        top = 120f,
        right = 200f,
        bottom = 220f,
        imageWidth = 960,
        imageHeight = 540
    )
}
