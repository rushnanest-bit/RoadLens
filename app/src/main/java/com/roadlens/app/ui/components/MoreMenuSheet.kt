package com.roadlens.app.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * Bottom sheet for the sixth "More" navigation destination, hosting isolated Demo Mode entry/exit.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MoreMenuSheet(
    isDemoMode: Boolean,
    isTransitioning: Boolean,
    transitionMessage: String?,
    onStartDemoMode: () -> Unit,
    onExitDemoMode: () -> Unit,
    onOpenDemoReplay: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier
) {
    val brandNavy = Color(0xFF0B1F3A)
    val brandTeal = Color(0xFF0EA5A4)
    val sheetState = rememberModalBottomSheetState(
        skipPartiallyExpanded = true,
        confirmValueChange = { !isTransitioning }
    )

    ModalBottomSheet(
        onDismissRequest = { if (!isTransitioning) onDismiss() },
        sheetState = sheetState,
        containerColor = Color.White,
        modifier = modifier
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp).padding(bottom = 28.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column {
                    Text("More", fontSize = 20.sp, fontWeight = FontWeight.Bold, color = brandNavy)
                    Text(
                        text = if (isDemoMode) "DEMO MODE ACTIVE" else "LIVE MODE ACTIVE",
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold,
                        color = if (isDemoMode) brandTeal else Color(0xFF64748B),
                        letterSpacing = 1.sp
                    )
                }
                TextButton(
                    onClick = { if (!isTransitioning) onDismiss() },
                    enabled = !isTransitioning,
                    contentPadding = PaddingValues(horizontal = 8.dp)
                ) {
                    Text(
                        "Close",
                        fontWeight = FontWeight.SemiBold,
                        color = if (isTransitioning) Color(0xFF94A3B8) else Color(0xFF475569)
                    )
                }
            }
            HorizontalDivider(color = Color(0xFFE2E8F0))
            Spacer(Modifier.height(16.dp))

            Surface(
                color = if (isDemoMode) Color(0xFFE6F7F5) else Color(0xFFF8FAFC),
                shape = RoundedCornerShape(16.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text(
                        text = if (isDemoMode) "Demonstration Workspace" else "Demo Mode",
                        fontSize = 16.sp,
                        fontWeight = FontWeight.Bold,
                        color = brandNavy
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = if (isDemoMode) {
                            "Demo data is isolated from LIVE scanning and production storage."
                        } else {
                            "Explore RoadLens workflows with isolated Demo data without affecting LIVE records."
                        },
                        fontSize = 13.sp,
                        color = Color(0xFF475569)
                    )
                    Spacer(Modifier.height(14.dp))
                    if (isDemoMode) {
                        Button(
                            onClick = onOpenDemoReplay,
                            enabled = !isTransitioning,
                            colors = ButtonDefaults.buttonColors(containerColor = brandNavy, contentColor = Color.White),
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text("Open Demo Video Replay", fontWeight = FontWeight.SemiBold)
                        }
                        Spacer(Modifier.height(8.dp))
                        OutlinedButton(
                            onClick = onExitDemoMode,
                            enabled = !isTransitioning,
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text("Exit Demo Mode", fontWeight = FontWeight.SemiBold, color = brandNavy)
                        }
                    } else {
                        Button(
                            onClick = onStartDemoMode,
                            enabled = !isTransitioning,
                            colors = ButtonDefaults.buttonColors(containerColor = brandNavy, contentColor = Color.White),
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text("Start Demo Mode", fontWeight = FontWeight.SemiBold)
                        }
                    }
                    if (isTransitioning) {
                        Spacer(Modifier.height(10.dp))
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp, color = brandTeal)
                            Text("Changing mode…", fontSize = 12.sp, color = Color(0xFF475569))
                        }
                    }
                    transitionMessage?.let { msg ->
                        Spacer(Modifier.height(10.dp))
                        Text(msg, fontSize = 13.sp, color = Color(0xFFB42318))
                    }
                }
            }
        }
    }
}
