package com.roadlens.app.domain.model

/**
 * Supported reviewer-assigned severity levels for road defects.
 * Assigned exclusively by human reviewers; never inferred from AI confidence.
 * Strictly under 100 lines per project engineering rules.
 */
enum class DefectSeverity(val label: String) {
    LOW("Low"),
    MEDIUM("Medium"),
    HIGH("High"),
    CRITICAL("Critical");

    companion object {
        fun fromDbValue(value: String?): DefectSeverity? =
            value?.trim()?.uppercase()?.let { normalized ->
                entries.firstOrNull { it.name == normalized }
            }

        fun normalizeOrNull(value: String?): String? {
            if (value == null) return null
            val parsed = fromDbValue(value)
                ?: throw IllegalArgumentException("Unsupported defect severity: $value")
            return parsed.name
        }
    }
}
