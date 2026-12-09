package com.roadlens.app.ui.components

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * Feedback dialogs for Report export errors and completed ZIP downloads.
 * Strictly under 100 lines per project engineering rules.
 */
@Composable
internal fun ReportExportFeedbackDialogs(
    exportError: String?,
    exportSuccessMessage: String?,
    onDismissError: () -> Unit,
    onDismissSuccess: () -> Unit,
    brandNavy: Color = Color(0xFF0B1F3A)
) {
    exportError?.let { errorMessage ->
        AlertDialog(
            onDismissRequest = onDismissError,
            title = { Text("Export Failed", fontWeight = FontWeight.Bold, color = brandNavy) },
            text = { Text(errorMessage, fontSize = 13.sp, color = Color(0xFF334155)) },
            confirmButton = {
                TextButton(onClick = onDismissError) {
                    Text("Dismiss", fontWeight = FontWeight.SemiBold, color = brandNavy)
                }
            },
            containerColor = Color.White,
            shape = RoundedCornerShape(14.dp)
        )
    }

    exportSuccessMessage?.let { successMessage ->
        AlertDialog(
            onDismissRequest = onDismissSuccess,
            title = { Text("ZIP Saved", fontWeight = FontWeight.Bold, color = brandNavy) },
            text = { Text(successMessage, fontSize = 13.sp, color = Color(0xFF334155)) },
            confirmButton = {
                TextButton(onClick = onDismissSuccess) {
                    Text("OK", fontWeight = FontWeight.SemiBold, color = brandNavy)
                }
            },
            containerColor = Color.White,
            shape = RoundedCornerShape(14.dp)
        )
    }
}
