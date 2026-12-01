package com.roadlens.app.ui.components

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Matrix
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
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.google.common.util.concurrent.ListenableFuture
import com.roadlens.app.ai.RoadDefectDetector
import com.roadlens.app.ai.YoloConstants.CLASS_COLORS
import com.roadlens.app.domain.model.RoadDetection
import java.util.Locale
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import kotlin.math.max

/**
 * CameraX live camera scanning component with 1 FPS paced inference and KEEP_ONLY_LATEST backpressure.
 * Strictly under 200 lines per project engineering rules.
 */
@Composable
fun CameraXLiveScannerView(
    detector: RoadDefectDetector,
    isScanningActive: Boolean,
    onFrameAnalyzed: (detections: List<RoadDetection>, timestampMs: Long) -> Unit,
    modifier: Modifier = Modifier,
    onCameraError: (Throwable) -> Unit = {},
    cameraProviderFutureProvider: (Context) -> ListenableFuture<ProcessCameraProvider> = {
        ProcessCameraProvider.getInstance(it)
    }
) {
    val lifecycleOwner = LocalLifecycleOwner.current
    var currentDetections by remember { mutableStateOf<List<RoadDetection>>(emptyList()) }
    var cameraError by remember { mutableStateOf<String?>(null) }
    val cameraExecutor = remember { Executors.newSingleThreadExecutor() }
    var lastAnalyzedTime by remember { mutableLongStateOf(0L) }

    val currentIsActive by rememberUpdatedState(isScanningActive)
    val currentOnFrameAnalyzed by rememberUpdatedState(onFrameAnalyzed)
    val currentOnCameraError by rememberUpdatedState(onCameraError)

    val textPaint = remember {
        Paint(Paint.ANTI_ALIAS_FLAG).apply { color = android.graphics.Color.BLACK; textSize = 26f; isFakeBoldText = true }
    }
    val bgPaint = remember { Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL } }

    DisposableEffect(Unit) {
        onDispose { cameraExecutor.shutdown() }
    }

    Box(
        modifier = modifier.fillMaxWidth().height(280.dp).clip(RoundedCornerShape(16.dp)).background(Color.Black),
        contentAlignment = Alignment.Center
    ) {
        AndroidView(
            factory = { ctx ->
                PreviewView(ctx).apply {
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

                        val preview = Preview.Builder().build().also {
                            it.surfaceProvider = this.surfaceProvider
                        }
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
                                val results = processCameraFrameBitmap(rawBitmap, rotation, detector)
                                if (results != null) {
                                    ContextCompat.getMainExecutor(ctx).execute {
                                        currentDetections = results
                                        currentOnFrameAnalyzed(results, now)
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
            drawCameraScannerDetections(currentDetections, textPaint, bgPaint)
        }

        cameraError?.let { message ->
            Text(message, color = Color.White, fontSize = 13.sp, textAlign = TextAlign.Center, modifier = Modifier.padding(16.dp))
        }
    }
}

internal fun shouldAnalyzeCameraFrame(
    isScanningActive: Boolean,
    nowMs: Long,
    lastAnalyzedMs: Long,
    minIntervalMs: Long = 1000L
): Boolean = isScanningActive && (nowMs - lastAnalyzedMs >= minIntervalMs)

internal fun processCameraFrameBitmap(
    rawBitmap: Bitmap?,
    rotationDegrees: Int,
    detector: RoadDefectDetector
): List<RoadDetection>? {
    if (rawBitmap == null) return null
    val bitmap = if (rotationDegrees != 0) {
        val matrix = Matrix().apply { postRotate(rotationDegrees.toFloat()) }
        val rotated = Bitmap.createBitmap(rawBitmap, 0, 0, rawBitmap.width, rawBitmap.height, matrix, true)
        rawBitmap.recycle()
        rotated
    } else {
        rawBitmap
    }
    return try {
        runCatching { detector.detectOnly(bitmap) }.getOrNull()
    } finally {
        bitmap.recycle()
    }
}

internal fun DrawScope.drawCameraScannerDetections(
    detections: List<RoadDetection>,
    textPaint: Paint,
    bgPaint: Paint
) {
    for (det in detections) {
        val colorInt = CLASS_COLORS.getOrElse(det.classIndex) { android.graphics.Color.RED }
        val left = det.normLeft * size.width
        val top = det.normTop * size.height
        val width = (det.normRight - det.normLeft) * size.width
        val height = (det.normBottom - det.normTop) * size.height
        drawRect(Color(colorInt), Offset(left, top), Size(width, height), style = Stroke(width = 3.dp.toPx()))

        val label = "${det.className} ${String.format(Locale.US, "%.2f", det.confidence)}"
        val padding = 8f
        val labelWidth = textPaint.measureText(label) + (padding * 2)
        val labelHeight = textPaint.textSize + (padding * 2)
        val labelTop = max(0f, top - labelHeight)

        bgPaint.color = colorInt
        drawContext.canvas.nativeCanvas.apply {
            drawRect(left, labelTop, left + labelWidth, labelTop + labelHeight, bgPaint)
            drawText(label, left + padding, labelTop + textPaint.textSize + (padding / 2), textPaint)
        }
    }
}
