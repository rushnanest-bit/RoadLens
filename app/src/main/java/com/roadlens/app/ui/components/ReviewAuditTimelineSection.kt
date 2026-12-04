package com.roadlens.app.ui.components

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
import androidx.compose.material3.CircularProgressIndicator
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
import com.roadlens.app.data.local.entity.ReviewActionEntity
import com.roadlens.app.domain.util.FormattedReviewAuditItem
import com.roadlens.app.domain.util.ReviewAuditFormatter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Chronological audit history timeline section inside ReviewDetailSheet.
 * Strictly under 150 lines per project engineering rules.
 */
@Composable
internal fun ReviewAuditTimelineSection(
    auditHistory: List<ReviewActionEntity>,
    isAuditLoading: Boolean,
    modifier: Modifier = Modifier
) {
    val orderedItems = remember(auditHistory) {
        ReviewAuditFormatter.sortChronological(auditHistory).map(ReviewAuditFormatter::format)
    }

    Column(modifier = modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text("Audit Timeline", fontSize = 14.sp, fontWeight = FontWeight.Bold, color = Color(0xFF0B1F3A))
            Surface(color = Color(0xFFF1F5F9), shape = RoundedCornerShape(8.dp)) {
                Text(
                    text = "${orderedItems.size} event${if (orderedItems.size == 1) "" else "s"}",
                    fontSize = 11.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = Color(0xFF475569),
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
                )
            }
        }

        when {
            isAuditLoading -> Row(verticalAlignment = Alignment.CenterVertically) {
                CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp, color = Color(0xFF0EA5A4))
                Spacer(Modifier.width(8.dp))
                Text("Loading audit history...", fontSize = 12.sp, color = Color(0xFF64748B))
            }
            orderedItems.isEmpty() -> Surface(color = Color(0xFFF8FAFC), shape = RoundedCornerShape(10.dp), modifier = Modifier.fillMaxWidth()) {
                Text(
                    text = "No review actions recorded yet.",
                    fontSize = 12.sp,
                    color = Color(0xFF94A3B8),
                    modifier = Modifier.padding(12.dp)
                )
            }
            else -> Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                orderedItems.forEachIndexed { index, item ->
                    AuditTimelineRow(
                        item = item,
                        showConnector = index < orderedItems.lastIndex
                    )
                }
            }
        }
    }
}

@Composable
private fun AuditTimelineRow(item: FormattedReviewAuditItem, showConnector: Boolean) {
    val dotColor = auditActionAccentColor(item.actionType)
    val timestamp = remember(item.actionAt) {
        SimpleDateFormat("dd MMM yyyy • HH:mm:ss", Locale.getDefault()).format(Date(item.actionAt))
    }

    Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.Top) {
        Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.padding(top = 4.dp)) {
            Box(modifier = Modifier.size(10.dp).clip(CircleShape).background(dotColor))
            if (showConnector) {
                Spacer(Modifier.height(4.dp))
                Box(modifier = Modifier.width(2.dp).height(34.dp).background(Color(0xFFE2E8F0)))
            }
        }
        Spacer(Modifier.width(10.dp))
        Surface(color = Color(0xFFF8FAFC), shape = RoundedCornerShape(10.dp), modifier = Modifier.weight(1f)) {
            Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(item.title, fontSize = 12.sp, fontWeight = FontWeight.Bold, color = dotColor)
                    Text(timestamp, fontSize = 10.sp, color = Color(0xFF94A3B8))
                }
                Spacer(Modifier.height(2.dp))
                Text(item.description, fontSize = 12.sp, color = Color(0xFF1F2937))
                item.reviewerLabel?.let { reviewer ->
                    Spacer(Modifier.height(2.dp))
                    Text("Reviewer: $reviewer", fontSize = 10.sp, color = Color(0xFF64748B), fontWeight = FontWeight.Medium)
                }
            }
        }
    }
}

private fun auditActionAccentColor(actionType: String): Color = when (actionType) {
    "CONFIRMED" -> Color(0xFF0EA5A4)
    "DISMISSED" -> Color(0xFF64748B)
    "REOPENED" -> Color(0xFFD97706)
    "RELABELLED" -> Color(0xFF0284C7)
    "SEVERITY_UPDATED" -> Color(0xFFEA580C)
    "NOTE_UPDATED" -> Color(0xFF7C3AED)
    else -> Color(0xFF475569)
}
