package com.roadlens.app.domain.model

import com.roadlens.app.ai.YoloConstants
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Unit tests for RoadDefectClass shared domain catalog lookups and validation.
 * Strictly under 120 lines per project engineering rules.
 */
class RoadDefectClassTest {

    @Test
    fun validClasses_matchExpectedIdsCodesAndLabels() {
        assertEquals(4, RoadDefectClass.validClasses.size)
        assertEquals(YoloConstants.CLASS_NAMES, RoadDefectClass.CLASS_NAMES)
        assertEquals("D00", RoadDefectClass.LONGITUDINAL_CRACK.code)
        assertEquals("D10", RoadDefectClass.TRANSVERSE_CRACK.code)
        assertEquals("D20", RoadDefectClass.ALLIGATOR_CRACK.code)
        assertEquals("D40", RoadDefectClass.POTHOLE.code)
    }

    @Test
    fun fromClassId_returnsMatchingClassOrNullForInvalid() {
        assertEquals(RoadDefectClass.LONGITUDINAL_CRACK, RoadDefectClass.fromClassId(0))
        assertEquals(RoadDefectClass.TRANSVERSE_CRACK, RoadDefectClass.fromClassId(1))
        assertEquals(RoadDefectClass.ALLIGATOR_CRACK, RoadDefectClass.fromClassId(2))
        assertEquals(RoadDefectClass.POTHOLE, RoadDefectClass.fromClassId(3))
        assertNull(RoadDefectClass.fromClassId(-1))
        assertNull(RoadDefectClass.fromClassId(4))
        assertNull(RoadDefectClass.fromClassId(null))
    }

    @Test
    fun fromClassName_handlesTrimmedCaseInsensitiveAndRejectsInvalidOrBlank() {
        assertEquals(RoadDefectClass.POTHOLE, RoadDefectClass.fromClassName("Pothole (D40)"))
        assertEquals(RoadDefectClass.ALLIGATOR_CRACK, RoadDefectClass.fromClassName("  alligator crack (d20) "))
        assertNull(RoadDefectClass.fromClassName(null))
        assertNull(RoadDefectClass.fromClassName(""))
        assertNull(RoadDefectClass.fromClassName("   "))
        assertNull(RoadDefectClass.fromClassName("Manhole"))
    }

    @Test(expected = IllegalArgumentException::class)
    fun requireValidClassId_rejectsOutOfRangeId() {
        RoadDefectClass.requireValidClassId(4)
    }

    @Test(expected = IllegalArgumentException::class)
    fun requireValidClassName_rejectsBlankLabel() {
        RoadDefectClass.requireValidClassName("   ")
    }
}
