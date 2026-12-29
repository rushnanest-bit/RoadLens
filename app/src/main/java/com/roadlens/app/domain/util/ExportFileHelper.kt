package com.roadlens.app.domain.util

import android.app.Activity
import android.content.ClipData
import android.content.Context
import android.content.Intent
import androidx.core.content.FileProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Handles collision-resistant export file creation, stale cache cleanup, UTF-8 BOM CSV writing,
 * cleanup on failed/cancelled exports, and FileProvider share intents with ClipData permission propagation.
 * Strictly under 200 lines per project engineering rules.
 */
object ExportFileHelper {

    const val DEFAULT_MAX_AGE_MS: Long = 24L * 60L * 60L * 1000L
    private const val DEFAULT_PREFIX = "roadlens_inspection_report"
    private val UTF8_BOM = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte())
    private val exportCounter = AtomicLong(0L)

    fun sanitizeFilePrefix(prefix: String, defaultPrefix: String = DEFAULT_PREFIX): String =
        prefix.replace(Regex("[^A-Za-z0-9_-]"), "_").ifBlank { defaultPrefix }

    fun buildExportFileName(
        fileNamePrefix: String,
        extension: String,
        timestampMs: Long = System.currentTimeMillis(),
        defaultPrefix: String = DEFAULT_PREFIX
    ): String {
        val safePrefix = sanitizeFilePrefix(fileNamePrefix, defaultPrefix)
        val seq = exportCounter.incrementAndGet()
        return "${safePrefix}_${timestampMs}_${seq}.$extension"
    }

    fun cleanupStaleExports(
        exportDir: File,
        maxAgeMs: Long = DEFAULT_MAX_AGE_MS,
        nowMs: Long = System.currentTimeMillis()
    ) {
        if (!exportDir.exists() || !exportDir.isDirectory) return
        exportDir.listFiles()?.forEach { file ->
            if (file.isFile && (nowMs - file.lastModified()) > maxAgeMs) {
                runCatching { file.delete() }
            }
        }
    }

    fun createExportFile(
        context: Context,
        fileNamePrefix: String,
        extension: String,
        defaultPrefix: String = DEFAULT_PREFIX
    ): File {
        val exportDir = File(context.cacheDir, "exports").apply { mkdirs() }
        cleanupStaleExports(exportDir)
        return File(exportDir, buildExportFileName(fileNamePrefix, extension, defaultPrefix = defaultPrefix))
    }

    fun toUtf8BomBytes(content: String): ByteArray {
        val body = content.toByteArray(Charsets.UTF_8)
        return ByteArray(UTF8_BOM.size + body.size).apply {
            UTF8_BOM.copyInto(this, destinationOffset = 0)
            body.copyInto(this, destinationOffset = UTF8_BOM.size)
        }
    }

    fun writeUtf8Text(file: File, content: String): File = writeBinarySafely(file) { out ->
        out.write(content.toByteArray(Charsets.UTF_8))
    }

    fun writeUtf8BomText(file: File, content: String): File = writeBinarySafely(file) { out ->
        out.write(UTF8_BOM)
        out.write(content.toByteArray(Charsets.UTF_8))
    }

    fun writeBinarySafely(file: File, writer: (FileOutputStream) -> Unit): File {
        try {
            FileOutputStream(file).use { out ->
                writer(out)
                out.flush()
            }
            return file
        } catch (t: Throwable) {
            runCatching { file.delete() }
            throw t
        }
    }

    internal suspend fun exportAndShareSafely(
        ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
        isExportOwned: suspend () -> Boolean = { true },
        isFileReadable: (File) -> Boolean = { it.exists() && it.isFile && it.canRead() },
        deleteFile: (File) -> Boolean = { it.delete() },
        writeExportFile: () -> File,
        launchChooser: (File) -> Unit
    ) {
        val cleanedUp = AtomicBoolean(false)
        var createdFile: File? = null

        suspend fun cleanupCreatedFileOnce() {
            val target = createdFile ?: return
            if (!cleanedUp.compareAndSet(false, true)) return
            withContext(NonCancellable + ioDispatcher) {
                runCatching { deleteFile(target) }
            }
        }

        suspend fun ensureExportActive() {
            currentCoroutineContext().ensureActive()
            if (!isExportOwned()) throw CancellationException("Export ownership invalidated.")
        }

        try {
            ensureExportActive()
            val file = withContext(ioDispatcher) {
                ensureExportActive()
                writeExportFile().also { createdFile = it }
            }
            ensureExportActive()
            if (!isFileReadable(file)) {
                throw IOException("Export file is missing or unreadable: ${file.name}")
            }
            ensureExportActive()
            launchChooser(file)
        } catch (t: Throwable) {
            cleanupCreatedFileOnce()
            throw t
        }
    }

    fun shareExportFile(
        context: Context,
        file: File,
        mimeType: String,
        subject: String,
        chooserTitle: String
    ) {
        if (!file.exists() || !file.isFile || !file.canRead()) {
            throw IOException("Export file is missing or unreadable: ${file.name}")
        }
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
        val sendIntent = Intent(Intent.ACTION_SEND).apply {
            type = mimeType
            putExtra(Intent.EXTRA_SUBJECT, subject)
            putExtra(Intent.EXTRA_STREAM, uri)
            clipData = ClipData.newRawUri(file.name, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        val chooserIntent = Intent.createChooser(sendIntent, chooserTitle).apply {
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            if (context !is Activity) {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        }
        context.startActivity(chooserIntent)
    }
}
