package com.roadlens.app.data.demo

import org.junit.Assert.assertEquals
import org.junit.Test

class DemoVideoFrameSamplerTest {

    @Test
    fun computeUprightDimensions_handlesPortraitAndLandscapeRotations() {
        assertEquals(1920 to 1080, VideoFrameSamplingMath.computeUprightDimensions(1920, 1080, 0))
        assertEquals(1080 to 1920, VideoFrameSamplingMath.computeUprightDimensions(1920, 1080, 90))
        assertEquals(1920 to 1080, VideoFrameSamplingMath.computeUprightDimensions(1920, 1080, 180))
        assertEquals(1080 to 1920, VideoFrameSamplingMath.computeUprightDimensions(1920, 1080, 270))
        assertEquals(1080 to 1920, VideoFrameSamplingMath.computeUprightDimensions(1920, 1080, -90))
        assertEquals(0 to 0, VideoFrameSamplingMath.computeUprightDimensions(0, 1080, 90))
    }

    @Test
    fun computeBoundedDimensions_capsMaxEdgeAt960WhilePreservingAspectAndOrientation() {
        // 1080p landscape -> 960x540
        assertEquals(960 to 540, VideoFrameSamplingMath.computeBoundedDimensions(1920, 1080, 0, 960))
        // 1080p portrait (90 deg rotated) -> 540x960
        assertEquals(540 to 960, VideoFrameSamplingMath.computeBoundedDimensions(1920, 1080, 90, 960))
        // 720p landscape -> 960x540
        assertEquals(960 to 540, VideoFrameSamplingMath.computeBoundedDimensions(1280, 720, 0, 960))
        // Already within bound -> unchanged
        assertEquals(640 to 480, VideoFrameSamplingMath.computeBoundedDimensions(640, 480, 0, 960))
        assertEquals(480 to 640, VideoFrameSamplingMath.computeBoundedDimensions(640, 480, 270, 960))
    }

    @Test
    fun computeSampleTimestampsMs_samplesAtApproxOneFramePerSecond() {
        assertEquals(emptyList<Long>(), VideoFrameSamplingMath.computeSampleTimestampsMs(0L, 1_000L))
        assertEquals(listOf(0L), VideoFrameSamplingMath.computeSampleTimestampsMs(500L, 1_000L))
        assertEquals(listOf(0L, 1_000L, 2_000L), VideoFrameSamplingMath.computeSampleTimestampsMs(3_000L, 1_000L))
        assertEquals(listOf(0L, 1_000L, 2_000L, 3_000L), VideoFrameSamplingMath.computeSampleTimestampsMs(3_500L, 1_000L))
    }

    @Test(expected = IllegalArgumentException::class)
    fun computeSampleTimestampsMs_rejectsNonPositiveInterval() {
        VideoFrameSamplingMath.computeSampleTimestampsMs(5_000L, 0L)
    }

    @Test
    fun videoSource_derivesReadableLabels() {
        val asset = DemoVideoSource.BundledAsset("samples/road_clip.mp4")
        assertEquals("road_clip.mp4", asset.label)

        val blankAsset = DemoVideoSource.BundledAsset("road.mp4")
        assertEquals("road.mp4", blankAsset.label)

        assertEquals("IMG_2780.MOV", DemoVideoSource.ContentUri.deriveLabel("IMG_2780.MOV"))
        assertEquals("Selected Video", DemoVideoSource.ContentUri.deriveLabel("   "))
        assertEquals("Selected Video", DemoVideoSource.ContentUri.deriveLabel(null))
    }

    @Test
    fun parseHasVideoTrack_parsesExplicitValuesAndLeavesUnknownAsNull() {
        assertEquals(true, VideoFrameSamplingMath.parseHasVideoTrack("yes"))
        assertEquals(true, VideoFrameSamplingMath.parseHasVideoTrack(" YES "))
        assertEquals(true, VideoFrameSamplingMath.parseHasVideoTrack("true"))
        assertEquals(true, VideoFrameSamplingMath.parseHasVideoTrack("1"))

        assertEquals(false, VideoFrameSamplingMath.parseHasVideoTrack("no"))
        assertEquals(false, VideoFrameSamplingMath.parseHasVideoTrack(" No "))
        assertEquals(false, VideoFrameSamplingMath.parseHasVideoTrack("false"))
        assertEquals(false, VideoFrameSamplingMath.parseHasVideoTrack("0"))

        assertEquals(null, VideoFrameSamplingMath.parseHasVideoTrack(null))
        assertEquals(null, VideoFrameSamplingMath.parseHasVideoTrack(""))
        assertEquals(null, VideoFrameSamplingMath.parseHasVideoTrack("   "))
        assertEquals(null, VideoFrameSamplingMath.parseHasVideoTrack("unknown"))
    }
}
