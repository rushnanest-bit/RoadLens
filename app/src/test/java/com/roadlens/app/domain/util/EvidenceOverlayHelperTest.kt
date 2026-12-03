package com.roadlens.app.domain.util

import com.roadlens.app.data.local.entity.DetectionEventEntity
import com.roadlens.app.domain.model.DefectSeverity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests for EvidenceOverlayHelper bounding-box scaling, fallback dimensions,
 * effective classification labels, severity formatting, and multi-detection ordering.
 * Strictly under 200 lines per project engineering rules.
 */
class EvidenceOverlayHelperTest {

    private fun baseEvent(
        eventId: Long = 1L,
        classId: Int = 3,
        className: String = "Pothole (D40)",
        confidence: Float = 0.91f,
        left: Float = 160f,
        top: Float = 90f,
        right: Float = 480f,
        bottom: Float = 270f,
        imageWidth: Int = 1280,
        imageHeight: Int = 720,
        finalClassId: Int? = null,
        reviewerClass: String? = null,
        severity: String? = null
    ) = DetectionEventEntity(
        eventId = eventId,
        sessionId = "sess-1",
        capturedAt = 1000L,
        classId = classId,
        className = className,
        confidence = confidence,
        left = left,
        top = top,
        right = right,
        bottom = bottom,
        imageWidth = imageWidth,
        imageHeight = imageHeight,
        finalClassId = finalClassId,
        reviewerClass = reviewerClass,
        severity = severity
    )

    @Test
    fun mapEventsToOverlays_scalesAndCentersWithAspectRatioLetterboxing() {
        // 1280x720 (16:9) inside 640x640 square container -> scale = 0.5, drawnHeight = 360, offsetY = 140
        val event = baseEvent(left = 160f, top = 90f, right = 480f, bottom = 270f, imageWidth = 1280, imageHeight = 720)
        val overlays = EvidenceOverlayHelper.mapEventsToOverlays(event, emptyList(), viewWidth = 640f, viewHeight = 640f)

        assertEquals(1, overlays.size)
        val rect = overlays.single().rect
        assertEquals(80f, rect.left, 0.5f)
        assertEquals(185f, rect.top, 0.5f)
        assertEquals(240f, rect.right, 0.5f)
        assertEquals(275f, rect.bottom, 0.5f)
    }

    @Test
    fun mapEventsToOverlays_portraitImageInWideViewport_appliesHorizontalOffset() {
        // 600x1200 (1:2) inside 900x600 viewport -> scale = 0.5, drawnWidth = 300, offsetX = 300
        val event = baseEvent(left = 100f, top = 200f, right = 500f, bottom = 1000f, imageWidth = 600, imageHeight = 1200)
        val overlays = EvidenceOverlayHelper.mapEventsToOverlays(event, emptyList(), viewWidth = 900f, viewHeight = 600f)

        val rect = overlays.single().rect
        assertEquals(350f, rect.left, 0.5f)
        assertEquals(100f, rect.top, 0.5f)
        assertEquals(550f, rect.right, 0.5f)
        assertEquals(500f, rect.bottom, 0.5f)
    }

    @Test
    fun mapEventsToOverlays_usesFallbackImageDimensionsForLegacyZeroSizeEvents() {
        val legacyEvent = baseEvent(left = 200f, top = 100f, right = 600f, bottom = 300f, imageWidth = 0, imageHeight = 0)
        val overlays = EvidenceOverlayHelper.mapEventsToOverlays(
            primaryEvent = legacyEvent,
            relatedEvents = emptyList(),
            viewWidth = 800f,
            viewHeight = 400f,
            fallbackImageWidth = 1600,
            fallbackImageHeight = 800
        )

        val rect = overlays.single().rect
        assertEquals(100f, rect.left, 0.5f)
        assertEquals(50f, rect.top, 0.5f)
        assertEquals(300f, rect.right, 0.5f)
        assertEquals(150f, rect.bottom, 0.5f)
    }

    @Test
    fun mapEventsToOverlays_distinguishesOriginalAndCorrectedClassificationsAndSeverity() {
        val unreviewed = baseEvent(eventId = 1L, classId = 0, className = "Longitudinal Crack (D00)", confidence = 0.84f, severity = null)
        val corrected = baseEvent(
            eventId = 2L,
            classId = 0,
            className = "Longitudinal Crack (D00)",
            confidence = 0.84f,
            finalClassId = 3,
            reviewerClass = "Pothole (D40)",
            severity = "HIGH"
        )

        val unreviewedOverlay = EvidenceOverlayHelper.mapEventsToOverlays(unreviewed, emptyList(), 1280f, 720f).single()
        assertEquals("Longitudinal Crack (D00)", unreviewedOverlay.effectiveClassName)
        assertEquals("Longitudinal Crack (D00)", unreviewedOverlay.originalClassName)
        assertNull(unreviewedOverlay.severity)
        assertEquals("Longitudinal Crack (D00) 84%", unreviewedOverlay.label)

        val correctedOverlay = EvidenceOverlayHelper.mapEventsToOverlays(corrected, emptyList(), 1280f, 720f).single()
        assertEquals(3, correctedOverlay.effectiveClassId)
        assertEquals("Pothole (D40)", correctedOverlay.effectiveClassName)
        assertEquals("Longitudinal Crack (D00)", correctedOverlay.originalClassName)
        assertEquals(DefectSeverity.HIGH, correctedOverlay.severity)
        assertEquals("Pothole (D40) 84% • High", correctedOverlay.label)
    }

    @Test
    fun mapEventsToOverlays_rendersMultipleDetectionsWithPrimaryLast() {
        val primary = baseEvent(eventId = 10L, classId = 3, className = "Pothole (D40)", severity = "CRITICAL")
        val sibling = baseEvent(
            eventId = 11L,
            classId = 2,
            className = "Alligator Crack (D20)",
            left = 600f,
            top = 300f,
            right = 900f,
            bottom = 500f
        )

        val overlays = EvidenceOverlayHelper.mapEventsToOverlays(
            primaryEvent = primary,
            relatedEvents = listOf(sibling, primary),
            viewWidth = 1280f,
            viewHeight = 720f
        )

        assertEquals(2, overlays.size)
        assertEquals(11L, overlays[0].eventId)
        assertFalse(overlays[0].isPrimary)
        assertEquals(10L, overlays[1].eventId)
        assertTrue(overlays[1].isPrimary)
        assertEquals("Pothole (D40) 91% • Critical", overlays[1].label)
    }

    @Test
    fun mapEventsToOverlays_skipsInvalidDimensionsOrZeroAreaBoxes() {
        val zeroBox = baseEvent(left = 50f, top = 50f, right = 50f, bottom = 100f)
        assertTrue(EvidenceOverlayHelper.mapEventsToOverlays(zeroBox, emptyList(), 640f, 480f).isEmpty())
        assertTrue(EvidenceOverlayHelper.mapEventsToOverlays(baseEvent(), emptyList(), 0f, 480f).isEmpty())
        assertTrue(EvidenceOverlayHelper.mapEventsToOverlays(baseEvent(imageWidth = 0, imageHeight = 0), emptyList(), 640f, 480f).isEmpty())
    }
}
