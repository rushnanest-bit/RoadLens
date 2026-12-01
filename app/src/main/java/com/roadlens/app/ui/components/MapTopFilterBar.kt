package com.roadlens.app.ui.components

import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.roadlens.app.domain.model.MapDefectFilter
import com.roadlens.app.domain.model.MapStatusFilter

/**
 * Top overlay styled with RoadLens navy/teal theme with location search,
 * and compact side-by-side dropdown menus for defect category and review status.
 * Strictly under 200 lines per project engineering rules.
 */
@Composable
fun MapTopFilterBar(
    hazardCount: Int,
    defectFilter: MapDefectFilter,
    onDefectFilterSelected: (MapDefectFilter) -> Unit,
    statusFilter: MapStatusFilter,
    onStatusFilterSelected: (MapStatusFilter) -> Unit,
    onSearchLocation: (String) -> Unit,
    modifier: Modifier = Modifier,
    isSearching: Boolean = false
) {
    var searchQuery by remember { mutableStateOf("") }
    val focusManager = LocalFocusManager.current

    val brandNavy = Color(0xFF0B1F3A)
    val brandTeal = Color(0xFF0EA5A4)
    val softTeal = Color(0xFFCCFBF1)
    val textPrimary = Color(0xFF0F172A)
    val textSecondary = Color(0xFF64748B)
    val inputBackground = Color(0xFFF1F5F9)

    Surface(
        shape = RoundedCornerShape(18.dp),
        color = Color.White.copy(alpha = 0.96f),
        shadowElevation = 6.dp,
        modifier = modifier
            .fillMaxWidth()
            .padding(top = 16.dp, start = 16.dp, end = 16.dp)
            .border(1.dp, Color(0xFFE5E7EB), RoundedCornerShape(18.dp))
    ) {
        Column(modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "Road Monitoring",
                    fontSize = 17.sp,
                    fontWeight = FontWeight.Bold,
                    color = brandNavy
                )
                Surface(shape = RoundedCornerShape(10.dp), color = softTeal) {
                    Text(
                        text = "$hazardCount ${if (hazardCount == 1) "hazard" else "hazards"}",
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold,
                        color = Color(0xFF0F766E),
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                    )
                }
            }

            Spacer(Modifier.height(10.dp))

            OutlinedTextField(
                value = searchQuery,
                onValueChange = { searchQuery = it },
                placeholder = { Text("Search city, road, or area...", fontSize = 13.sp, color = textSecondary) },
                singleLine = true,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                keyboardActions = KeyboardActions(onSearch = {
                    focusManager.clearFocus()
                    onSearchLocation(searchQuery)
                }),
                leadingIcon = { Text("⌕", fontSize = 16.sp, color = textSecondary, fontWeight = FontWeight.Bold) },
                trailingIcon = {
                    if (isSearching) {
                        CircularProgressIndicator(modifier = Modifier.size(16.dp), color = brandNavy, strokeWidth = 2.dp)
                    } else if (searchQuery.isNotBlank()) {
                        IconButton(onClick = { searchQuery = "" }) { Text("✕", fontSize = 13.sp, color = textSecondary) }
                    }
                },
                colors = OutlinedTextFieldDefaults.colors(
                    focusedTextColor = textPrimary,
                    unfocusedTextColor = textPrimary,
                    focusedContainerColor = inputBackground,
                    unfocusedContainerColor = inputBackground,
                    focusedBorderColor = brandTeal,
                    unfocusedBorderColor = Color(0xFFE5E7EB)
                ),
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.fillMaxWidth().height(48.dp)
            )

            Spacer(Modifier.height(10.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                DefectFilterDropdown(
                    defectFilter = defectFilter,
                    onDefectFilterSelected = onDefectFilterSelected,
                    brandNavy = brandNavy,
                    textPrimary = textPrimary,
                    textSecondary = textSecondary,
                    inputBackground = inputBackground,
                    modifier = Modifier.weight(1f)
                )
                StatusFilterDropdown(
                    statusFilter = statusFilter,
                    onStatusFilterSelected = onStatusFilterSelected,
                    brandNavy = brandNavy,
                    textPrimary = textPrimary,
                    textSecondary = textSecondary,
                    inputBackground = inputBackground,
                    modifier = Modifier.weight(1f)
                )
            }
        }
    }
}
