package com.roadlens.app.ui.components

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

@Composable
fun DemoReturnToLiveFab(
    isTransitioning: Boolean,
    onReturnToLive: () -> Unit,
    modifier: Modifier = Modifier,
    isStoppingScan: Boolean = false
) {
    val label = when {
        isStoppingScan -> "Stopping scan…"
        isTransitioning -> "Switching…"
        else -> "RETURN TO LIVE"
    }
    val containerColor = Color(0xFFB91C1C).copy(alpha = if (isTransitioning) 0.55f else 0.90f)

    Surface(
        onClick = onReturnToLive,
        enabled = !isTransitioning,
        shape = RoundedCornerShape(24.dp),
        color = containerColor,
        contentColor = Color.White,
        shadowElevation = 6.dp,
        modifier = modifier
            .defaultMinSize(minHeight = 48.dp)
            .testTag("demo_return_to_live_fab")
    ) {
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp)
        ) {
            Text(
                text = label,
                color = Color.White,
                fontSize = 12.sp,
                fontWeight = FontWeight.Bold,
                letterSpacing = 0.6.sp,
                maxLines = 1,
                softWrap = false
            )
        }
    }
}
