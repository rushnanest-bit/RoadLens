package com.roadlens.app.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.roadlens.app.domain.model.DefectSeverity
import com.roadlens.app.domain.model.RoadDefectClass
import com.roadlens.app.ui.viewmodel.ReviewFilter

/**
 * Status and optional classification/severity filter controls for the Defect Review screen.
 * Strictly under 200 lines per project engineering rules.
 */
@Composable
internal fun ReviewStatusFilterRow(
    selectedFilter: ReviewFilter,
    pendingCount: Int,
    confirmedCount: Int,
    dismissedCount: Int,
    onFilterSelected: (ReviewFilter) -> Unit,
    modifier: Modifier = Modifier
) {
    val totalCount = pendingCount + confirmedCount + dismissedCount
    Row(
        modifier = modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        ReviewFilter.entries.forEach { filter ->
            val count = when (filter) {
                ReviewFilter.PENDING -> pendingCount
                ReviewFilter.CONFIRMED -> confirmedCount
                ReviewFilter.DISMISSED -> dismissedCount
                ReviewFilter.ALL -> totalCount
            }
            val selected = selectedFilter == filter
            val activeBg = when (filter) {
                ReviewFilter.PENDING -> Color(0xFFD97706)
                ReviewFilter.CONFIRMED -> Color(0xFF0EA5A4)
                ReviewFilter.DISMISSED -> Color(0xFF64748B)
                ReviewFilter.ALL -> Color(0xFF0B1F3A)
            }
            Surface(
                onClick = { onFilterSelected(filter) },
                shape = RoundedCornerShape(10.dp),
                color = if (selected) activeBg else Color.White,
                border = if (!selected) BorderStroke(1.dp, Color(0xFFE2E8F0)) else null
            ) {
                Text(
                    text = "${filter.label} ($count)",
                    color = if (selected) Color.White else Color(0xFF334155),
                    fontSize = 12.sp,
                    fontWeight = if (selected) FontWeight.Bold else FontWeight.SemiBold,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)
                )
            }
        }
    }
}

@Composable
internal fun ReviewOptionalFiltersRow(
    selectedClass: RoadDefectClass?,
    selectedSeverity: DefectSeverity?,
    onClassSelected: (RoadDefectClass?) -> Unit,
    onSeveritySelected: (DefectSeverity?) -> Unit,
    onClearOptionalFilters: () -> Unit,
    modifier: Modifier = Modifier
) {
    Row(
        modifier = modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        ClassFilterDropdown(selectedClass, onClassSelected, Modifier.weight(1.3f))
        SeverityFilterDropdown(selectedSeverity, onSeveritySelected, Modifier.weight(1f))
        if (selectedClass != null || selectedSeverity != null) {
            Surface(
                onClick = onClearOptionalFilters,
                shape = RoundedCornerShape(10.dp),
                color = Color(0xFFFEE2E2),
                modifier = Modifier.height(38.dp)
            ) {
                Box(contentAlignment = Alignment.Center, modifier = Modifier.padding(horizontal = 10.dp)) {
                    Text("Clear filters", color = Color(0xFF991B1B), fontSize = 11.sp, fontWeight = FontWeight.Bold)
                }
            }
        }
    }
}

@Composable
private fun ClassFilterDropdown(
    selectedClass: RoadDefectClass?,
    onClassSelected: (RoadDefectClass?) -> Unit,
    modifier: Modifier = Modifier
) {
    var expanded by remember { mutableStateOf(false) }
    val label = selectedClass?.let { formatDefectClassFilterLabel(it) } ?: "All Classes"
    Box(modifier = modifier) {
        ReviewDropdownChip(label, selectedClass != null, expanded) { expanded = true }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }, modifier = Modifier.background(Color.White)) {
            FilterMenuItem("All Classes", selectedClass == null) { onClassSelected(null); expanded = false }
            RoadDefectClass.validClasses.forEach { defectClass ->
                FilterMenuItem(formatDefectClassFilterLabel(defectClass), selectedClass == defectClass) {
                    onClassSelected(defectClass); expanded = false
                }
            }
        }
    }
}

@Composable
private fun SeverityFilterDropdown(
    selectedSeverity: DefectSeverity?,
    onSeveritySelected: (DefectSeverity?) -> Unit,
    modifier: Modifier = Modifier
) {
    var expanded by remember { mutableStateOf(false) }
    Box(modifier = modifier) {
        ReviewDropdownChip(selectedSeverity?.name ?: "All Severities", selectedSeverity != null, expanded) { expanded = true }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }, modifier = Modifier.background(Color.White)) {
            FilterMenuItem("All Severities", selectedSeverity == null) { onSeveritySelected(null); expanded = false }
            DefectSeverity.entries.forEach { severity ->
                FilterMenuItem(severity.name, selectedSeverity == severity) {
                    onSeveritySelected(severity); expanded = false
                }
            }
        }
    }
}

@Composable
private fun FilterMenuItem(label: String, isSelected: Boolean, onClick: () -> Unit) {
    DropdownMenuItem(
        text = {
            Text(
                text = label,
                fontSize = 13.sp,
                fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Normal,
                color = if (isSelected) Color(0xFF0B1F3A) else Color(0xFF1F2937)
            )
        },
        onClick = onClick
    )
}

@Composable
private fun ReviewDropdownChip(label: String, isActive: Boolean, expanded: Boolean, onClick: () -> Unit) {
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(10.dp),
        color = if (isActive) Color(0xFF0B1F3A) else Color.White,
        border = if (!isActive) BorderStroke(1.dp, Color(0xFFE2E8F0)) else null,
        modifier = Modifier.fillMaxWidth().height(38.dp)
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                text = label, fontSize = 12.sp, fontWeight = FontWeight.SemiBold,
                color = if (isActive) Color.White else Color(0xFF1F2937),
                maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false)
            )
            Text(
                text = if (expanded) "▴" else "▾", fontSize = 11.sp,
                color = if (isActive) Color.White else Color(0xFF64748B), modifier = Modifier.padding(start = 4.dp)
            )
        }
    }
}

internal fun formatDefectClassFilterLabel(defectClass: RoadDefectClass): String =
    "${defectClass.code} – ${defectClass.label.substringBefore(" (")}"
