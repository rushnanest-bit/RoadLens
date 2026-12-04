package com.roadlens.app.ui.util

import android.graphics.BitmapFactory
import android.util.LruCache
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.max

data class LoadedEvidenceImage(val bitmap: ImageBitmap, val sourceWidth: Int, val sourceHeight: Int)
data class EvidenceImageLoadState(val image: LoadedEvidenceImage? = null, val isLoading: Boolean = false)

/**
 * Bounded LRU thumbnail/preview decoder for offline visual evidence JPEGs.
 * Strictly under 100 lines per project engineering rules.
 */
object EvidenceImageLoader {
    private val maxCacheKb = (Runtime.getRuntime().maxMemory() / 1024L / 16L).toInt().coerceIn(4 * 1024, 16 * 1024)
    private val bitmapCache = object : LruCache<String, LoadedEvidenceImage>(maxCacheKb) {
        override fun sizeOf(key: String, value: LoadedEvidenceImage): Int =
            max(1, (value.bitmap.width * value.bitmap.height * 4) / 1024)
    }

    internal fun cacheKey(path: String, maxDimensionPx: Int): String = "$path@$maxDimensionPx"
    fun getCached(path: String?, maxDimensionPx: Int): ImageBitmap? = getCachedWithMetadata(path, maxDimensionPx)?.bitmap
    fun getCachedWithMetadata(path: String?, maxDimensionPx: Int): LoadedEvidenceImage? = path?.let { bitmapCache.get(cacheKey(it, maxDimensionPx)) }
    fun clearCache() = bitmapCache.evictAll()

    suspend fun loadSubsampled(path: String?, maxDimensionPx: Int): ImageBitmap? =
        loadSubsampledWithMetadata(path, maxDimensionPx)?.bitmap

    suspend fun loadSubsampledWithMetadata(path: String?, maxDimensionPx: Int): LoadedEvidenceImage? {
        if (path.isNullOrBlank()) return null
        val key = cacheKey(path, maxDimensionPx)
        bitmapCache.get(key)?.let { return it }
        return withContext(Dispatchers.IO) {
            val file = File(path)
            if (!file.exists() || !file.isFile || file.length() <= 0L) return@withContext null
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.absolutePath, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return@withContext null
            val sampleSize = calculateInSampleSize(bounds.outWidth, bounds.outHeight, maxDimensionPx)
            val decodeOpts = BitmapFactory.Options().apply { inSampleSize = sampleSize }
            val decoded = runCatching { BitmapFactory.decodeFile(file.absolutePath, decodeOpts)?.asImageBitmap() }.getOrNull() ?: return@withContext null
            LoadedEvidenceImage(decoded, bounds.outWidth, bounds.outHeight).also { bitmapCache.put(key, it) }
        }
    }

    internal fun calculateInSampleSize(width: Int, height: Int, maxDimensionPx: Int): Int {
        var inSampleSize = 1
        val target = max(1, maxDimensionPx)
        while ((width / inSampleSize) > target * 2 || (height / inSampleSize) > target * 2) inSampleSize *= 2
        return inSampleSize
    }
}

@Composable
fun rememberEvidenceImage(path: String?, maxDimensionPx: Int): State<ImageBitmap?> {
    val state = remember(path, maxDimensionPx) { mutableStateOf(EvidenceImageLoader.getCached(path, maxDimensionPx)) }
    LaunchedEffect(path, maxDimensionPx) { state.value = EvidenceImageLoader.loadSubsampled(path, maxDimensionPx) }
    return state
}

@Composable
fun rememberEvidenceImageState(path: String?, maxDimensionPx: Int): State<EvidenceImageLoadState> {
    val state = remember(path, maxDimensionPx) {
        val cached = EvidenceImageLoader.getCachedWithMetadata(path, maxDimensionPx)
        mutableStateOf(EvidenceImageLoadState(image = cached, isLoading = cached == null && !path.isNullOrBlank()))
    }
    LaunchedEffect(path, maxDimensionPx) {
        state.value = if (path.isNullOrBlank()) {
            EvidenceImageLoadState(image = null, isLoading = false)
        } else {
            EvidenceImageLoadState(image = EvidenceImageLoader.loadSubsampledWithMetadata(path, maxDimensionPx), isLoading = false)
        }
    }
    return state
}
