package com.roadlens.app.ui.components

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Paint
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.google.common.util.concurrent.ListenableFuture
import com.roadlens.app.ai.RoadDefectDetector
import com.roadlens.app.domain.model.RoadDetection
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors

/**
 * CameraX live camera scanning component with 1 FPS paced inference, KEEP_ONLY_LATEST backpressure,
 * explicit upright snapshot transfer, and aspect-matched bounding-box overlay transformation.
 * Strictly under 200 lines per project engineering rules.
 */
@Composable
fun CameraXLiveScannerView(
    detector: RoadDefectDetector,
    isScanningActive: Boolean,
    onFrameAnalyzed: (detections: List<RoadDetection>, timestampMs: Long) -> Unit = { _, _ -> },
    modifier: Modifier = Modifier,
    onCameraError: (Throwable) -> Unit = {},
    onFrameCaptured: ((detections: List<RoadDetection>, timestampMs: Long, frameBitmap: Bitmap?) -> Unit)? = null,
    cameraProviderFutureProvider: (Context) -> ListenableFuture<ProcessCameraProvider> = {
        ProcessCameraProvider.getInstance(it)
    }
) {
    val lifecycleOwner = LocalLifecycleOwner.current
    var currentDetections by remember { mutableStateOf<List<RoadDetection>>(emptyList()) }
    var analyzedImageSize by remember { mutableStateOf(0 to 0) }
    var cameraError by remember { mutableStateOf<String?>(null) }
    val cameraExecutor = remember { Executors.newSingleThreadExecutor() }
    var lastAnalyzedTime by remember { mutableLongStateOf(0L) }

    val currentIsActive by rememberUpdatedState(isScanningActive)
    val currentOnFrameAnalyzed by rememberUpdatedState(onFrameAnalyzed)
    val currentOnFrameCaptured by rememberUpdatedState(onFrameCaptured)
    val currentOnCameraError by rememberUpdatedState(onCameraError)

    val textPaint = remember {
        Paint(Paint.ANTI_ALIAS_FLAG).apply { color = android.graphics.Color.BLACK; textSize = 26f; isFakeBoldText = true }
    }
    val bgPaint = remember { Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL } }

    DisposableEffect(Unit) { onDispose { cameraExecutor.shutdown() } }

    Box(
        modifier = modifier.fillMaxWidth().height(280.dp).clip(RoundedCornerShape(16.dp)).background(Color.Black),
        contentAlignment = Alignment.Center
    ) {
        AndroidView(
            factory = { ctx ->
                PreviewView(ctx).apply {
                    scaleType = PreviewView.ScaleType.FIT_CENTER
                    val cameraProviderFuture = cameraProviderFutureProvider(ctx)
                    cameraProviderFuture.addListener({
                        val cameraProvider = try {
                            cameraProviderFuture.get()
                        } catch (e: Exception) {
                            val cause = if (e is ExecutionException) e.cause ?: e else e
                            cameraError = cause.localizedMessage ?: "Camera unavailable"
                            currentOnCameraError(cause)
                            return@addListener
                        }

                        val preview = Preview.Builder().build().also { it.surfaceProvider = this.surfaceProvider }
                        val imageAnalysis = ImageAnalysis.Builder()
                            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                            .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
                            .build()

                        imageAnalysis.setAnalyzer(cameraExecutor) { imageProxy ->
                            val now = System.currentTimeMillis()
                            if (shouldAnalyzeCameraFrame(currentIsActive, now, lastAnalyzedTime)) {
                                lastAnalyzedTime = now
                                val rotation = imageProxy.imageInfo.rotationDegrees
                                val rawBitmap = runCatching { imageProxy.toBitmap() }.getOrNull()
                                val analysis = analyzeCameraFrameWithSnapshot(rawBitmap, rotation, detector, currentOnFrameCaptured != null)
                                if (analysis != null) {
                                    ContextCompat.getMainExecutor(ctx).execute {
                                        if (!currentIsActive) {
                                            analysis.snapshotBitmap?.let { if (!it.isRecycled) it.recycle() }
                                            return@execute
                                        }
                                        analyzedImageSize = analysis.imageWidth to analysis.imageHeight
                                        currentDetections = analysis.detections
                                        val capturedCallback = currentOnFrameCaptured
                                        if (capturedCallback != null) {
                                            capturedCallback(analysis.detections, now, analysis.snapshotBitmap)
                                        } else {
                                            analysis.snapshotBitmap?.let { if (!it.isRecycled) it.recycle() }
                                            currentOnFrameAnalyzed(analysis.detections, now)
                                        }
                                    }
                                }
                            }
                            imageProxy.close()
                        }

                        runCatching {
                            cameraProvider.unbindAll()
                            cameraProvider.bindToLifecycle(lifecycleOwner, CameraSelector.DEFAULT_BACK_CAMERA, preview, imageAnalysis)
                        }.onFailure { error ->
                            cameraError = error.localizedMessage ?: "Failed to bind camera"
                            currentOnCameraError(error)
                        }
                    }, ContextCompat.getMainExecutor(ctx))
                }
            },
            modifier = Modifier.fillMaxSize()
        )

        Canvas(modifier = Modifier.fillMaxSize()) {
            drawCameraScannerDetections(currentDetections, textPaint, bgPaint, analyzedImageSize.first, analyzedImageSize.second)
        }

        cameraError?.let { message ->
            Text(message, color = Color.White, fontSize = 13.sp, textAlign = TextAlign.Center, modifier = Modifier.padding(16.dp))
        }
    }
}
