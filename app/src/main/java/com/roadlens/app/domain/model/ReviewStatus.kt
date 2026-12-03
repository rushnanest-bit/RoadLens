package com.roadlens.app.domain.model

/**
 * Supported human review workflow statuses for road detection events.
 * Strictly under 100 lines per project engineering rules.
 */
enum class ReviewStatus(val label: String) {
    PENDING("Pending"),
    CONFIRMED("Confirmed"),
    DISMISSED("Dismissed");

    companion object {
        fun fromDbValue(value: String?): ReviewStatus? =
            value?.trim()?.uppercase()?.let { normalized ->
                entries.firstOrNull { it.name == normalized }
            }

        fun requireValid(value: String): String =
            fromDbValue(value)?.name
                ?: throw IllegalArgumentException("Unsupported review status: $value")
    }
}
