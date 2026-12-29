package com.roadlens.app.ui.components

import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight

/**
 * Confirmation and post-exit warning dialogs for safely returning from Demo Mode to LIVE Mode.
 */
@Composable
fun DemoStopScanExitDialog(
    onCancel: () -> Unit,
    onConfirmStopAndExit: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onCancel,
        containerColor = Color.White,
        title = {
            Text(
                "Stop Active Scan & Return to LIVE?",
                color = Color(0xFF0B1F3A),
                fontWeight = FontWeight.Bold
            )
        },
        text = {
            Text(
                "A Demo camera scan is currently active. Stopping it will save pending Demo scan work and return you to LIVE Mode."
            )
        },
        dismissButton = {
            TextButton(onClick = onCancel) {
                Text("Cancel")
            }
        },
        confirmButton = {
            Button(
                onClick = onConfirmStopAndExit,
                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFDC2626))
            ) {
                Text("Stop Scan & Return to LIVE", color = Color.White, fontWeight = FontWeight.SemiBold)
            }
        }
    )
}

@Composable
fun DemoExitNoticeDialog(
    message: String,
    onDismiss: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = Color.White,
        title = {
            Text(
                "Demo Exit Notice",
                color = Color(0xFFB42318),
                fontWeight = FontWeight.Bold
            )
        },
        text = { Text(message) },
        confirmButton = {
            Button(onClick = onDismiss) {
                Text("OK")
            }
        }
    )
}
