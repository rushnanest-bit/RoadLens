package com.roadlens.app.ui.components

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Paint
import android.location.Location
import android.os.SystemClock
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
import com.roadlens.app.domain.model.FrameGpsSnapshot
import com.roadlens.app.domain.model.RoadDetection
import com.roadlens.app.domain.util.GpsQualityHelper
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong

/**
 * CameraX live camera scanning component with 1 FPS paced inference, KEEP_ONLY_LATEST backpressure,
 * explicit upright snapshot transfer, and aspect-matched bounding-box overlay transformation.
 * Strictly under 200 lines per project engineering rules.
 */
@Composable
fun CameraXLiveScannerView(
    detector: RoadDefectDetector,
    isScanningActive: Boolean,
    modifier: Modifier = Modifier,
    onFrameAnalyzed: (detections: List<RoadDetection>, timestampMs: Long) -> Unit = { _, _ -> },
    onCameraError: (Throwable) -> Unit = {},
    locationProvider: () -> Location? = { null },
    onFrameCaptured: ((detections: List<RoadDetection>, timestampMs: Long, frameBitmap: Bitmap?, gpsSnapshot: FrameGpsSnapshot?) -> Unit)? = null,
    cameraProviderFutureProvider: (Context) -> ListenableFuture<ProcessCameraProvider> = {
        ProcessCameraProvider.getInstance(it)
    }
) {
    val lifecycleOwner = LocalLifecycleOwner.current
    var currentDetections by remember { mutableStateOf<List<RoadDetection>>(emptyList()) }
    var analyzedImageSize by remember { mutableStateOf(0 to 0) }
    var cameraError by remember { mutableStateOf<String?>(null) }
    val lastAnalyzedTime = remember { AtomicLong(0L) }

    val currentIsActive by rememberUpdatedState(isScanningActive)
    val currentOnFrameAnalyzed by rememberUpdatedState(onFrameAnalyzed)
    val currentLocationProvider by rememberUpdatedState(locationProvider)
    val currentOnFrameCaptured by rememberUpdatedState(onFrameCaptured)
    val currentOnCameraError by rememberUpdatedState(onCameraError)

    val textPaint = remember {
        Paint(Paint.ANTI_ALIAS_FLAG).apply { color = android.graphics.Color.BLACK; textSize = 26f; isFakeBoldText = true }
    }
    val bgPaint = remember { Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL } }

    val controller = remember(lifecycleOwner) {
        CameraScannerLifecycleController<Preview, ImageAnalysis>(
            executor = Executors.newSingleThreadExecutor(),
            clearAnalyzerFn = { it.clearAnalyzer() },
            onError = { error, fallback ->
                cameraError = error.localizedMessage ?: fallback
                currentOnCameraError(error)
            }
        )
    }

    DisposableEffect(controller) { onDispose { controller.dispose() } }

    Box(
        modifier = modifier.fillMaxWidth().height(280.dp).clip(RoundedCornerShape(16.dp)).background(Color.Black),
        contentAlignment = Alignment.Center
    ) {
        key(lifecycleOwner) {
            AndroidView(
                factory = { ctx ->
                    PreviewView(ctx).apply {
                        scaleType = PreviewView.ScaleType.FIT_CENTER
                        val mainExecutor = ContextCompat.getMainExecutor(ctx)
                        val cameraProviderFuture = cameraProviderFutureProvider(ctx)
                        cameraProviderFuture.addListener({
                            if (controller.isDisposed) return@addListener
                            val cameraProvider = try {
                                cameraProviderFuture.get()
                            } catch (e: Exception) {
                                val cause = if (e is ExecutionException) e.cause ?: e else e
                                controller.onProviderError(cause)
                                return@addListener
                            }

                            controller.bindOwnedUseCases(
                                createPreview = { Preview.Builder().build().also { it.surfaceProvider = this.surfaceProvider } },
                                createImageAnalysis = { executor ->
                                    ImageAnalysis.Builder()
                                        .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                                        .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
                                        .build()
                                        .also { analysis ->
                                            analysis.setAnalyzer(executor) { imageProxy ->
                                                val frameEntryTimeMs = System.currentTimeMillis()
                                                val frameEntryElapsedNanos = SystemClock.elapsedRealtimeNanos()
                                                processImageProxyWithCloser(
                                                    isScanningActive = currentIsActive && !controller.isDisposed,
                                                    nowMs = frameEntryTimeMs,
                                                    lastAnalyzedMs = lastAnalyzedTime.get(),
                                                    onUpdateLastAnalyzedMs = { lastAnalyzedTime.set(it) },
                                                    closeImage = { imageProxy.close() },
                                                    analyze = {
                                                        val rotation = imageProxy.imageInfo.rotationDegrees
                                                        captureAndAnalyzeCameraFrame(
                                                            rawBitmapProvider = { runCatching { imageProxy.toBitmap() }.getOrNull() },
                                                            rotationDegrees = rotation,
                                                            detector = detector,
                                                            captureSnapshot = currentOnFrameCaptured != null
                                                        ) {
                                                            GpsQualityHelper.captureFrameSnapshot(
                                                                currentLocationProvider(),
                                                                frameEntryTimeMs,
                                                                frameEntryElapsedNanos
                                                            )
                                                        }
                                                    },
                                                    onAnalysisReady = { analysisResult ->
                                                        mainExecutor.execute {
                                                            if (!currentIsActive || controller.isDisposed) {
                                                                analysisResult.snapshotBitmap?.let { if (!it.isRecycled) it.recycle() }
                                                                return@execute
                                                            }
                                                            analyzedImageSize = analysisResult.imageWidth to analysisResult.imageHeight
                                                            currentDetections = analysisResult.detections
                                                            val capturedCallback = currentOnFrameCaptured
                                                            val frameTs = analysisResult.gpsSnapshot?.frameEntryTimestampMs ?: frameEntryTimeMs
                                                            if (capturedCallback != null) {
                                                                capturedCallback(analysisResult.detections, frameTs, analysisResult.snapshotBitmap, analysisResult.gpsSnapshot)
                                                            } else {
                                                                analysisResult.snapshotBitmap?.let { if (!it.isRecycled) it.recycle() }
                                                                currentOnFrameAnalyzed(analysisResult.detections, frameTs)
                                                            }
                                                        }
                                                    }
                                                )
                                            }
                                        }
                                },
                                bind = { preview, imageAnalysis ->
                                    cameraProvider.bindToLifecycle(lifecycleOwner, CameraSelector.DEFAULT_BACK_CAMERA, preview, imageAnalysis)
                                },
                                unbind = { preview, imageAnalysis ->
                                    cameraProvider.unbind(preview, imageAnalysis)
                                }
                            )
                        }, mainExecutor)
                    }
                },
                modifier = Modifier.fillMaxSize()
            )
        }

        Canvas(modifier = Modifier.fillMaxSize()) {
            drawCameraScannerDetections(currentDetections, textPaint, bgPaint, analyzedImageSize.first, analyzedImageSize.second)
        }

        cameraError?.let { message ->
            Text(message, color = Color.White, fontSize = 13.sp, textAlign = TextAlign.Center, modifier = Modifier.padding(16.dp))
        }
    }
}
