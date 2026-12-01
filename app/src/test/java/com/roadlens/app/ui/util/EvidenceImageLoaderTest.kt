package com.roadlens.app.ui.util

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Unit tests for EvidenceImageLoader subsampling calculation and cache key stability.
 * Strictly under 100 lines per project engineering rules.
 */
class EvidenceImageLoaderTest {

    @Test
    fun calculateInSampleSize_scalesDownOversizedImagesByPowerOfTwo() {
        // 1920x1080 with maxDimensionPx=160 -> half=960x540 -> sampleSize 4 (480x270 <= 320? 8 -> 240x135 <= 320)
        assertEquals(8, EvidenceImageLoader.calculateInSampleSize(1920, 1080, 160))
        // 640x480 with maxDimensionPx=1080 -> fits without downsampling
        assertEquals(1, EvidenceImageLoader.calculateInSampleSize(640, 480, 1080))
        // 4000x3000 with maxDimensionPx=1080 -> 2x downsampling -> 2000x1500 <= 2160
        assertEquals(2, EvidenceImageLoader.calculateInSampleSize(4000, 3000, 1080))
    }

    @Test
    fun cacheKey_distinguishesThumbnailAndFullViewerSizes() {
        assertEquals(
            "/data/evidence/ann_1.jpg@160",
            EvidenceImageLoader.cacheKey("/data/evidence/ann_1.jpg", 160)
        )
        assertEquals(
            "/data/evidence/ann_1.jpg@1080",
            EvidenceImageLoader.cacheKey("/data/evidence/ann_1.jpg", 1080)
        )
    }
}
