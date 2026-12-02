package com.roadlens.app.ui.components

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.roadlens.app.data.local.entity.DetectionEventEntity
import com.roadlens.app.ui.util.rememberEvidenceImage
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Modal viewer for inspecting captured Annotated and Original road defect evidence offline.
 * Strictly under 150 lines per project engineering rules.
 */
@Composable
fun EvidenceViewerDialog(
    event: DetectionEventEntity,
    onDismiss: () -> Unit
) {
    val brandNavy = Color(0xFF0B1F3A)
    var showOriginal by remember(event.eventId, event.evidencePath, event.originalEvidencePath) {
        mutableStateOf(event.evidencePath == null && event.originalEvidencePath != null)
    }
    val activePath = if (showOriginal) event.originalEvidencePath else event.evidencePath
    val imageBitmap by rememberEvidenceImage(activePath, maxDimensionPx = 1080)
    val fileExists = remember(activePath) { !activePath.isNullOrBlank() && File(activePath).exists() }
    val formattedDate = remember(event.capturedAt) {
        SimpleDateFormat("MMM dd, yyyy • HH:mm:ss", Locale.getDefault()).format(Date(event.capturedAt))
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(event.className, fontWeight = FontWeight.Bold, fontSize = 17.sp, color = brandNavy)
                Surface(color = Color(0xFFE0F2FE), shape = RoundedCornerShape(6.dp)) {
                    Text(
                        "${(event.confidence * 100).toInt()}%",
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                        fontWeight = FontWeight.Bold,
                        fontSize = 12.sp,
                        color = brandNavy
                    )
                }
            }
        },
        text = {
            Column(modifier = Modifier.fillMaxWidth()) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                    FilterChip(
                        selected = !showOriginal,
                        onClick = { showOriginal = false },
                        enabled = event.evidencePath != null,
                        label = { Text("Annotated", fontSize = 12.sp) }
                    )
                    FilterChip(
                        selected = showOriginal,
                        onClick = { showOriginal = true },
                        enabled = event.originalEvidencePath != null,
                        label = { Text("Original", fontSize = 12.sp) }
                    )
                }
                Spacer(Modifier.height(10.dp))

                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(220.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(Color(0xFF0F172A)),
                    contentAlignment = Alignment.Center
                ) {
                    val bmp = imageBitmap
                    if (bmp != null) {
                        Image(
                            bitmap = bmp,
                            contentDescription = if (showOriginal) "Original frame" else "Annotated frame",
                            contentScale = ContentScale.Fit,
                            modifier = Modifier.fillMaxSize()
                        )
                    } else {
                        val msg = if (!fileExists) "Evidence image unavailable on device." else "Loading image..."
                        Text(msg, color = Color(0xFFCBD5E1), fontSize = 12.sp, textAlign = TextAlign.Center, modifier = Modifier.padding(16.dp))
                    }
                }

                Spacer(Modifier.height(10.dp))
                val lat = event.latitude?.let { String.format(Locale.US, "%.5f", it) } ?: "N/A"
                val lon = event.longitude?.let { String.format(Locale.US, "%.5f", it) } ?: "N/A"
                Text("Captured: $formattedDate", fontSize = 12.sp, color = Color(0xFF4B5563))
                Text("Location (${event.locationSource}): $lat, $lon", fontSize = 12.sp, color = Color(0xFF4B5563))
            }
        },
        confirmButton = {
            Button(
                onClick = onDismiss,
                colors = ButtonDefaults.buttonColors(containerColor = brandNavy),
                shape = RoundedCornerShape(10.dp)
            ) {
                Text("Close Viewer", color = Color.White, fontWeight = FontWeight.SemiBold)
            }
        },
        containerColor = Color.White,
        shape = RoundedCornerShape(16.dp)
    )
}
