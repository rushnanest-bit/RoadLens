package com.roadlens.app.domain.util

import android.content.ContentResolver
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import java.io.IOException
import java.io.OutputStream

/**
 * Abstraction for writing binary downloads to Android MediaStore (or test sinks).
 */
internal interface DownloadsOutputWriter {
    suspend fun writeZip(
        fileName: String,
        writer: (OutputStream) -> Unit
    ): Uri
}

/**
 * Writes ZIP files into `Downloads/RoadLens/` via Scoped Storage [MediaStore.Downloads] (API 29+).
 * Uses `IS_PENDING = 1` during writes and deletes incomplete pending rows on error or cancellation.
 * Strictly under 150 lines per project engineering rules.
 */
internal class MediaStoreDownloadsWriter(
    private val contentResolver: ContentResolver,
    private val collectionUri: Uri = MediaStore.Downloads.EXTERNAL_CONTENT_URI,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val relativePath: String = "${Environment.DIRECTORY_DOWNLOADS}/RoadLens"
) : DownloadsOutputWriter {

    constructor(context: Context, ioDispatcher: CoroutineDispatcher = Dispatchers.IO) : this(
        contentResolver = context.applicationContext.contentResolver,
        ioDispatcher = ioDispatcher
    )

    override suspend fun writeZip(
        fileName: String,
        writer: (OutputStream) -> Unit
    ): Uri = withContext(ioDispatcher) {
        val pendingValues = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
            put(MediaStore.MediaColumns.MIME_TYPE, ZIP_MIME_TYPE)
            put(MediaStore.MediaColumns.RELATIVE_PATH, relativePath)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }

        val itemUri = contentResolver.insert(collectionUri, pendingValues)
            ?: throw IOException("Unable to create Downloads entry for $fileName.")

        try {
            val outputStream = contentResolver.openOutputStream(itemUri)
                ?: throw IOException("Unable to open Downloads output stream for $fileName.")

            outputStream.use { out ->
                writer(out)
                out.flush()
            }

            val publishValues = ContentValues().apply {
                put(MediaStore.MediaColumns.IS_PENDING, 0)
            }
            val updated = contentResolver.update(itemUri, publishValues, null, null)
            if (updated <= 0) {
                throw IOException("Unable to finalize Downloads entry for $fileName.")
            }
            itemUri
        } catch (t: Throwable) {
            withContext(NonCancellable) {
                runCatching { contentResolver.delete(itemUri, null, null) }
            }
            throw t
        }
    }

    companion object {
        const val ZIP_MIME_TYPE = "application/zip"
    }
}
