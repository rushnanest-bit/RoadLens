package com.roadlens.app.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * Shared dropdown menu items for CSV, PDF, and GeoJSON inspection exports.
 * Strictly under 100 lines per project engineering rules.
 */
@Composable
internal fun ReportExportFormatDropdown(
    expanded: Boolean,
    onDismissRequest: () -> Unit,
    brandNavy: Color,
    onExportCsv: () -> Unit,
    onExportPdf: () -> Unit,
    onExportGeoJson: () -> Unit
) {
    DropdownMenu(
        expanded = expanded,
        onDismissRequest = onDismissRequest,
        modifier = Modifier.background(Color.White)
    ) {
        DropdownMenuItem(
            text = { Text("Export as CSV", color = brandNavy, fontWeight = FontWeight.SemiBold, fontSize = 13.sp) },
            onClick = {
                onDismissRequest()
                onExportCsv()
            }
        )
        DropdownMenuItem(
            text = { Text("Export as PDF", color = brandNavy, fontWeight = FontWeight.SemiBold, fontSize = 13.sp) },
            onClick = {
                onDismissRequest()
                onExportPdf()
            }
        )
        DropdownMenuItem(
            text = { Text("Export as GeoJSON", color = brandNavy, fontWeight = FontWeight.SemiBold, fontSize = 13.sp) },
            onClick = {
                onDismissRequest()
                onExportGeoJson()
            }
        )
    }
}

@Composable
internal fun FleetExportMenuButton(
    enabled: Boolean,
    brandNavy: Color,
    onExportCsv: () -> Unit,
    onExportPdf: () -> Unit,
    onExportGeoJson: () -> Unit
) {
    var expanded by remember { mutableStateOf(false) }
    Box(modifier = Modifier.fillMaxWidth()) {
        Button(
            onClick = { expanded = true },
            colors = ButtonDefaults.buttonColors(containerColor = brandNavy),
            shape = RoundedCornerShape(10.dp),
            enabled = enabled,
            modifier = Modifier.fillMaxWidth()
        ) {
            Text("Export", color = Color.White, fontWeight = FontWeight.Bold, fontSize = 13.sp)
        }
        ReportExportFormatDropdown(
            expanded = expanded,
            onDismissRequest = { expanded = false },
            brandNavy = brandNavy,
            onExportCsv = onExportCsv,
            onExportPdf = onExportPdf,
            onExportGeoJson = onExportGeoJson
        )
    }
}
