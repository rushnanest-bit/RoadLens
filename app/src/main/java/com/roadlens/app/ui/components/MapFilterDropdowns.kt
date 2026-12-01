package com.roadlens.app.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.roadlens.app.domain.model.MapDefectFilter
import com.roadlens.app.domain.model.MapStatusFilter

@Composable
internal fun DefectFilterDropdown(
    defectFilter: MapDefectFilter,
    onDefectFilterSelected: (MapDefectFilter) -> Unit,
    brandNavy: Color,
    textPrimary: Color,
    textSecondary: Color,
    inputBackground: Color,
    modifier: Modifier = Modifier
) {
    var expanded by remember { mutableStateOf(false) }
    val isActive = defectFilter != MapDefectFilter.ALL

    Box(modifier = modifier) {
        FilterChipSurface(
            label = defectFilter.title,
            isActive = isActive,
            expanded = expanded,
            activeBg = brandNavy,
            textPrimary = textPrimary,
            textSecondary = textSecondary,
            inputBackground = inputBackground,
            onClick = { expanded = true }
        )

        DropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false },
            modifier = Modifier.background(Color.White)
        ) {
            MapDefectFilter.entries.forEach { f ->
                DropdownMenuItem(
                    text = {
                        Text(
                            f.title,
                            fontWeight = if (defectFilter == f) FontWeight.Bold else FontWeight.Normal,
                            color = if (defectFilter == f) brandNavy else textPrimary,
                            fontSize = 13.sp
                        )
                    },
                    onClick = {
                        onDefectFilterSelected(f)
                        expanded = false
                    },
                    trailingIcon = {
                        if (defectFilter == f) {
                            Text("✓", color = brandNavy, fontWeight = FontWeight.Bold, fontSize = 14.sp)
                        }
                    }
                )
            }
        }
    }
}

@Composable
internal fun StatusFilterDropdown(
    statusFilter: MapStatusFilter,
    onStatusFilterSelected: (MapStatusFilter) -> Unit,
    brandNavy: Color,
    textPrimary: Color,
    textSecondary: Color,
    inputBackground: Color,
    modifier: Modifier = Modifier
) {
    var expanded by remember { mutableStateOf(false) }
    val isActive = statusFilter != MapStatusFilter.ALL
    val activeBg = when (statusFilter) {
        MapStatusFilter.PENDING -> Color(0xFFF59E0B)
        MapStatusFilter.CONFIRMED -> Color(0xFF0EA5A4)
        MapStatusFilter.DISMISSED -> Color(0xFF64748B)
        else -> brandNavy
    }

    Box(modifier = modifier) {
        FilterChipSurface(
            label = statusFilter.title,
            isActive = isActive,
            expanded = expanded,
            activeBg = activeBg,
            textPrimary = textPrimary,
            textSecondary = textSecondary,
            inputBackground = inputBackground,
            onClick = { expanded = true }
        )

        DropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false },
            modifier = Modifier.background(Color.White)
        ) {
            MapStatusFilter.entries.forEach { s ->
                val dotColor = when (s) {
                    MapStatusFilter.ALL -> null
                    MapStatusFilter.PENDING -> Color(0xFFF59E0B)
                    MapStatusFilter.CONFIRMED -> Color(0xFF0EA5A4)
                    MapStatusFilter.DISMISSED -> Color(0xFF64748B)
                }
                DropdownMenuItem(
                    leadingIcon = dotColor?.let { color ->
                        { Surface(shape = CircleShape, color = color, modifier = Modifier.size(8.dp)) {} }
                    },
                    text = {
                        Text(
                            s.title,
                            fontWeight = if (statusFilter == s) FontWeight.Bold else FontWeight.Normal,
                            color = if (statusFilter == s) brandNavy else textPrimary,
                            fontSize = 13.sp
                        )
                    },
                    onClick = {
                        onStatusFilterSelected(s)
                        expanded = false
                    },
                    trailingIcon = {
                        if (statusFilter == s) {
                            Text("✓", color = brandNavy, fontWeight = FontWeight.Bold, fontSize = 14.sp)
                        }
                    }
                )
            }
        }
    }
}

@Composable
private fun FilterChipSurface(
    label: String,
    isActive: Boolean,
    expanded: Boolean,
    activeBg: Color,
    textPrimary: Color,
    textSecondary: Color,
    inputBackground: Color,
    onClick: () -> Unit
) {
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(10.dp),
        color = if (isActive) activeBg else inputBackground,
        border = if (!isActive) BorderStroke(1.dp, Color(0xFFE5E7EB)) else null,
        modifier = Modifier.fillMaxWidth().height(38.dp)
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                text = label,
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold,
                color = if (isActive) Color.White else textPrimary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false)
            )
            Text(
                text = if (expanded) "▴" else "▾",
                fontSize = 11.sp,
                color = if (isActive) Color.White else textSecondary,
                modifier = Modifier.padding(start = 4.dp)
            )
        }
    }
}
