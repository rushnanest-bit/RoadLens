package com.roadlens.app.domain.util

import com.roadlens.app.data.local.entity.DetectionEventEntity

/**
 * Resolves effective road defect classifications without mutating original YOLO predictions.
 * Strictly under 100 lines per project engineering rules.
 */
object DetectionClassificationHelper {

    fun effectiveClassId(event: DetectionEventEntity): Int =
        event.finalClassId ?: event.classId

    fun effectiveClassName(event: DetectionEventEntity): String =
        event.reviewerClass?.takeIf { it.isNotBlank() } ?: event.className

    fun isRelabelled(event: DetectionEventEntity): Boolean {
        val classIdChanged = event.finalClassId != null && event.finalClassId != event.classId
        val classNameChanged = !event.reviewerClass.isNullOrBlank() && event.reviewerClass != event.className
        return classIdChanged || classNameChanged
    }
}

val DetectionEventEntity.effectiveClassId: Int
    get() = DetectionClassificationHelper.effectiveClassId(this)

val DetectionEventEntity.effectiveClassName: String
    get() = DetectionClassificationHelper.effectiveClassName(this)

val DetectionEventEntity.isRelabelled: Boolean
    get() = DetectionClassificationHelper.isRelabelled(this)
