package com.roadlens.app.ui.util

import android.graphics.BitmapFactory
import android.util.LruCache
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.produceState
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.max

/**
 * Bounded LRU thumbnail/preview decoder for offline visual evidence JPEGs.
 * Avoids decoding full-resolution bitmaps repeatedly during Compose recomposition.
 * Strictly under 100 lines per project engineering rules.
 */
object EvidenceImageLoader {

    private val maxCacheKb = (Runtime.getRuntime().maxMemory() / 1024L / 16L)
        .toInt()
        .coerceIn(4 * 1024, 16 * 1024)

    private val bitmapCache = object : LruCache<String, ImageBitmap>(maxCacheKb) {
        override fun sizeOf(key: String, value: ImageBitmap): Int =
            max(1, (value.width * value.height * 4) / 1024)
    }

    internal fun cacheKey(path: String, maxDimensionPx: Int): String = "$path@$maxDimensionPx"

    fun getCached(path: String?, maxDimensionPx: Int): ImageBitmap? =
        path?.let { bitmapCache.get(cacheKey(it, maxDimensionPx)) }

    fun clearCache() = bitmapCache.evictAll()

    suspend fun loadSubsampled(path: String?, maxDimensionPx: Int): ImageBitmap? {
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
            val decoded = runCatching {
                BitmapFactory.decodeFile(file.absolutePath, decodeOpts)?.asImageBitmap()
            }.getOrNull() ?: return@withContext null

            bitmapCache.put(key, decoded)
            decoded
        }
    }

    internal fun calculateInSampleSize(width: Int, height: Int, maxDimensionPx: Int): Int {
        var inSampleSize = 1
        val target = max(1, maxDimensionPx)
        while ((width / inSampleSize) > target * 2 || (height / inSampleSize) > target * 2) {
            inSampleSize *= 2
        }
        return inSampleSize
    }
}

@Composable
fun rememberEvidenceImage(path: String?, maxDimensionPx: Int): State<ImageBitmap?> {
    val cached = EvidenceImageLoader.getCached(path, maxDimensionPx)
    return produceState(initialValue = cached, key1 = path, key2 = maxDimensionPx) {
        value = EvidenceImageLoader.loadSubsampled(path, maxDimensionPx)
    }
}
