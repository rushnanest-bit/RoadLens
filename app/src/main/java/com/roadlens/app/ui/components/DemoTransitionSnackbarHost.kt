package com.roadlens.app.ui.components

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Snackbar
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

@Composable
fun rememberDemoTransitionSnackbarHostState(
    message: String?,
    onDismissMessage: () -> Unit,
): SnackbarHostState {
    val hostState = remember { SnackbarHostState() }
    val latestOnDismiss by rememberUpdatedState(onDismissMessage)
    LaunchedEffect(message) {
        if (message.isNullOrBlank()) {
            hostState.currentSnackbarData?.dismiss()
            return@LaunchedEffect
        }
        if (hostState.currentSnackbarData?.visuals?.message != message) {
            hostState.currentSnackbarData?.dismiss()
            val result = hostState.showSnackbar(
                message = message,
                actionLabel = "Dismiss",
                duration = SnackbarDuration.Indefinite,
            )
            if ((result == SnackbarResult.ActionPerformed) || (result == SnackbarResult.Dismissed)) {
                latestOnDismiss()
            }
        }
    }
    return hostState
}

@Composable
fun DemoTransitionSnackbarHost(
    hostState: SnackbarHostState,
    modifier: Modifier = Modifier,
) {
    SnackbarHost(
        hostState = hostState,
        modifier = modifier.testTag("demo_transition_snackbar_host"),
    ) { data ->
        Snackbar(
            shape = RoundedCornerShape(14.dp),
            containerColor = Color(0xFF7F1D1D),
            contentColor = Color.White,
            action = {
                data.visuals.actionLabel?.let { label ->
                    TextButton(onClick = { data.performAction() }) {
                        Text(label, color = Color(0xFFFECACA), fontWeight = FontWeight.Bold)
                    }
                }
            },
        ) {
            Text(data.visuals.message)
        }
    }
}
