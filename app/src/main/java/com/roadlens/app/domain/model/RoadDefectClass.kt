package com.roadlens.app.domain.model

/**
 * Canonical domain catalog of supported road defect classifications.
 * Independent of Android UI and YOLO inference implementation details.
 * Strictly under 100 lines per project engineering rules.
 */
enum class RoadDefectClass(
    val classId: Int,
    val code: String,
    val label: String
) {
    LONGITUDINAL_CRACK(0, "D00", "Longitudinal Crack (D00)"),
    TRANSVERSE_CRACK(1, "D10", "Transverse Crack (D10)"),
    ALLIGATOR_CRACK(2, "D20", "Alligator Crack (D20)"),
    POTHOLE(3, "D40", "Pothole (D40)");

    companion object {
        val validClasses: List<RoadDefectClass> = entries
        val CLASS_NAMES: List<String> = entries.map { it.label }

        fun fromClassId(classId: Int?): RoadDefectClass? =
            classId?.let { id -> entries.firstOrNull { it.classId == id } }

        fun fromClassName(className: String?): RoadDefectClass? {
            val cleaned = className?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            return entries.firstOrNull { it.label.equals(cleaned, ignoreCase = true) }
        }

        fun requireValidClassId(classId: Int): RoadDefectClass =
            fromClassId(classId)
                ?: throw IllegalArgumentException("Unsupported defect classId: $classId")

        fun requireValidClassName(className: String): RoadDefectClass =
            fromClassName(className)
                ?: throw IllegalArgumentException("Unsupported defect className: $className")
    }
}
