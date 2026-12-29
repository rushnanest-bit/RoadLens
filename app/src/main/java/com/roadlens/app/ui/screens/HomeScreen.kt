package com.roadlens.app.ui.screens

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.roadlens.app.R
import com.roadlens.app.data.demo.DemoVideoReplayState
import com.roadlens.app.ui.components.OverviewCard
import com.roadlens.app.ui.viewmodel.OverviewMetricsUiState

@Composable
fun HomeScreen(
    metrics: OverviewMetricsUiState,
    onStartScan: () -> Unit,
    modifier: Modifier = Modifier,
    onOpenPendingReview: () -> Unit = {},
    isDemoMode: Boolean = false,
    replayState: DemoVideoReplayState = DemoVideoReplayState.Idle,
    onOpenDemoReplay: () -> Unit = {}
) {
    val brandNavy = Color(0xFF0B1F3A)
    val brandTeal = Color(0xFF0EA5A4)
    val brandCyan = Color(0xFF2DD4BF)
    val brandAmber = Color(0xFFF59E0B)

    Column(
        modifier = modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 22.dp)
    ) {
        Spacer(Modifier.height(25.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("Road", color = brandNavy, fontSize = 24.sp, fontWeight = FontWeight.Bold, letterSpacing = (-0.5).sp)
                    Text("Lens", color = brandTeal, fontSize = 24.sp, fontWeight = FontWeight.Bold, letterSpacing = (-0.5).sp)
                }
                Text("DETECT · MAP · REVIEW", color = Color(0xFF64748B), fontSize = 10.sp, fontWeight = FontWeight.Bold, letterSpacing = 2.sp)
            }
            Image(
                painter = painterResource(id = R.drawable.ic_roadlens_emblem),
                contentDescription = "RoadLens Emblem",
                modifier = Modifier.size(52.dp).offset(y = 4.dp)
            )
        }
        if (isDemoMode && replayState is DemoVideoReplayState.Running) {
            Spacer(Modifier.height(16.dp))
            Surface(color = Color(0xFFE6F7F5), shape = RoundedCornerShape(16.dp), modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Demo Video Replay Running", color = brandNavy, fontSize = 16.sp, fontWeight = FontWeight.Bold)
                    Text(
                        "Continuing in background · ${replayState.sourceLabel}",
                        color = Color(0xFF0F766E),
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Medium
                    )
                    LinearProgressIndicator(progress = { replayState.progressFraction }, modifier = Modifier.fillMaxWidth())
                    Text(
                        "Frames: ${replayState.processedFrames} / ${replayState.totalFrames} · Detections: ${replayState.detectionsPersisted}",
                        color = Color(0xFF475569),
                        fontSize = 12.sp
                    )
                    Button(onClick = onOpenDemoReplay) { Text("View replay") }
                }
            }
        }
        Spacer(Modifier.height(24.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text("Road Defect Overview", color = Color(0xFF1F2937), fontSize = 20.sp, fontWeight = FontWeight.Bold)
            Text("ALL TIME", color = Color(0xFF6B7280), fontSize = 10.sp, letterSpacing = 1.sp)
        }
        Spacer(Modifier.height(15.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            OverviewCard("Total scans", metrics.totalScans.toString(), "◉", brandNavy, Modifier.weight(1f))
            OverviewCard("Road hazards", metrics.roadHazards.toString(), "⌖", brandAmber, Modifier.weight(1f))
        }
        Spacer(Modifier.height(12.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            OverviewCard("Potholes", metrics.potholes.toString(), "!", Color(0xFFE11D48), Modifier.weight(1f))
            OverviewCard(
                title = "Pending review",
                value = metrics.pendingReview.toString(),
                icon = "◷",
                accentColor = brandTeal,
                modifier = Modifier.weight(1f),
                onClick = onOpenPendingReview
            )
        }
        Spacer(Modifier.height(25.dp))
        Box(
            modifier = Modifier.fillMaxWidth()
                .background(Brush.linearGradient(listOf(brandNavy, Color(0xFF071527))), RoundedCornerShape(25.dp))
                .padding(22.dp)
        ) {
            Column {
                Text("Ready to scan\nthe roads?", color = Color.White, fontSize = 22.sp, fontWeight = FontWeight.Bold, lineHeight = 28.sp)
                Spacer(Modifier.height(8.dp))
                Text(
                    text = if (isDemoMode) {
                        "Run Live Fleet Scan or test media in Demo Dataset Lab."
                    } else {
                        "Run real-time fleet camera road defect detection."
                    },
                    color = Color(0xFF94A3B8),
                    fontSize = 13.sp
                )
                Spacer(Modifier.height(18.dp))
                Button(
                    onClick = onStartScan,
                    colors = ButtonDefaults.buttonColors(containerColor = brandCyan, contentColor = brandNavy),
                    shape = RoundedCornerShape(14.dp)
                ) {
                    Text("Start scanning", fontWeight = FontWeight.Bold)
                }
            }
        }
        Spacer(Modifier.height(if (isDemoMode) 88.dp else 25.dp))
    }
}
