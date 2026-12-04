package com.roadlens.app.data.local.entity

import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * Audit trail entry capturing a human review action on a detection event.
 * Preserves previous and new classifications separately from raw AI predictions per Spec 7.2.
 * Strictly under 200 lines per project engineering rules.
 */
@Entity(
    tableName = "review_actions",
    foreignKeys = [
        ForeignKey(
            entity = DetectionEventEntity::class,
            parentColumns = ["eventId"],
            childColumns = ["eventId"],
            onDelete = ForeignKey.CASCADE
        )
    ],
    indices = [
        Index("eventId"),
        Index("actionAt")
    ]
)
data class ReviewActionEntity(
    @PrimaryKey(autoGenerate = true)
    val actionId: Long = 0,
    val eventId: Long,
    val action: String, // CONFIRMED, DISMISSED, REOPENED, RELABELLED, NOTE_UPDATED, SEVERITY_UPDATED
    val previousClassId: Int? = null,
    val previousClassName: String? = null,
    val newClassId: Int? = null,
    val newClassName: String? = null,
    val reviewerLabel: String? = null,
    val actionAt: Long,
    val note: String? = null,
    val previousSeverity: String? = null,
    val newSeverity: String? = null
)
