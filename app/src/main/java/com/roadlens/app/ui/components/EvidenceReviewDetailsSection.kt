package com.roadlens.app.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.roadlens.app.data.local.entity.DetectionEventEntity
import com.roadlens.app.data.local.entity.ReviewActionEntity
import com.roadlens.app.domain.model.ReviewStatus
import com.roadlens.app.domain.util.EvidenceReviewSummaryHelper
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Visually distinct Review Details card displayed inside [EvidenceViewerDialog].
 * Strictly under 170 lines per project engineering rules.
 */
@Composable
internal fun EvidenceReviewDetailsSection(
    event: DetectionEventEntity,
    reviewActions: List<ReviewActionEntity>,
    onReviewDefect: ((Long) -> Unit)?,
    modifier: Modifier = Modifier
) {
    val brandNavy = Color(0xFF0B1F3A)
    val details = remember(event, reviewActions) {
        EvidenceReviewSummaryHelper.build(event, reviewActions)
    }
    val reviewedAtFormatted = remember(details.reviewedAtMs) {
        details.reviewedAtMs?.let {
            SimpleDateFormat("MMM dd, yyyy • HH:mm:ss", Locale.getDefault()).format(Date(it))
        }
    }

    val (statusLabel, statusTextColor, statusBgColor) = when (details.status) {
        ReviewStatus.PENDING -> Triple("Pending", Color(0xFFB45309), Color(0xFFFEF3C7))
        ReviewStatus.CONFIRMED -> Triple("Confirmed", Color(0xFF0F766E), Color(0xFFCCFBF1))
        ReviewStatus.DISMISSED -> Triple("Dismissed", Color(0xFF475569), Color(0xFFE2E8F0))
        null -> Triple(details.rawStatus, Color(0xFF475569), Color(0xFFE2E8F0))
    }

    Column(modifier = modifier.fillMaxWidth()) {
        HorizontalDivider(color = Color(0xFFE2E8F0))
        Spacer(Modifier.height(10.dp))

        Surface(
            color = Color(0xFFF8FAFC),
            shape = RoundedCornerShape(12.dp),
            border = BorderStroke(1.dp, Color(0xFFE2E8F0)),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(
                modifier = Modifier.padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "Review Details",
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Bold,
                        color = brandNavy
                    )
                    Surface(color = statusBgColor, shape = RoundedCornerShape(6.dp)) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(6.dp)
                                    .clip(CircleShape)
                                    .background(statusTextColor)
                            )
                            Spacer(Modifier.width(5.dp))
                            Text(
                                text = statusLabel,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Bold,
                                color = statusTextColor
                            )
                        }
                    }
                }

                when (details.status) {
                    ReviewStatus.PENDING -> {
                        Text(
                            text = "This defect is awaiting review.",
                            fontSize = 12.sp,
                            color = Color(0xFF334155)
                        )
                        if (onReviewDefect != null) {
                            Button(
                                onClick = { onReviewDefect(event.eventId) },
                                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF0F766E)),
                                shape = RoundedCornerShape(10.dp),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text(
                                    text = "Review This Defect",
                                    color = Color.White,
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 13.sp
                                )
                            }
                        }
                    }

                    ReviewStatus.CONFIRMED -> {
                        ReviewMetadataRow("Final Reviewed Classification", details.finalClassification)
                        details.severityLabel?.let { ReviewMetadataRow("Selected Severity", it) }
                        details.reviewerNotes?.let { ReviewMetadataRow("Reviewer Notes", it) }
                        reviewedAtFormatted?.let { ReviewMetadataRow("Reviewed At", it) }
                        details.reviewerIdentity?.let { ReviewMetadataRow("Reviewer", it) }
                    }

                    ReviewStatus.DISMISSED -> {
                        ReviewMetadataRow("Recorded Decision", "Dismissed during review")
                        details.reviewerNotes?.let { ReviewMetadataRow("Reviewer Notes", it) }
                        reviewedAtFormatted?.let { ReviewMetadataRow("Reviewed At", it) }
                        details.reviewerIdentity?.let { ReviewMetadataRow("Reviewer", it) }
                    }

                    null -> {
                        ReviewMetadataRow("Review Status", details.rawStatus)
                    }
                }
            }
        }
    }
}

@Composable
private fun ReviewMetadataRow(label: String, value: String) {
    Column(modifier = Modifier.fillMaxWidth()) {
        Text(
            text = label,
            fontSize = 10.sp,
            fontWeight = FontWeight.SemiBold,
            color = Color(0xFF64748B)
        )
        Text(
            text = value,
            fontSize = 12.sp,
            fontWeight = FontWeight.Medium,
            color = Color(0xFF0B1F3A)
        )
    }
}
