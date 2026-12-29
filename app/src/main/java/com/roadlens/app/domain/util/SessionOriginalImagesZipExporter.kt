package com.roadlens.app.domain.util

import android.graphics.BitmapFactory
import com.roadlens.app.data.local.entity.DetectionEventEntity
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.OutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

data class PreparedOriginalImage(
    val file: File,
    val entryName: String
)

data class PreparedOriginalImages(
    val validFiles: List<PreparedOriginalImage>,
    val skippedCount: Int
)

data class SessionZipExportResult(
    val fileName: String,
    val exportedCount: Int,
    val skippedCount: Int
)

sealed interface SessionZipExportOutcome {
    data class Success(val result: SessionZipExportResult) : SessionZipExportOutcome
    data class Failure(val message: String) : SessionZipExportOutcome
}

/**
 * Streams unique, validated original camera JPEGs for a single session into a ZIP archive
 * under `original/` without decoding full bitmaps into memory or modifying source files.
 * Strictly under 200 lines per project engineering rules.
 */
object SessionOriginalImagesZipExporter {

    private const val ENTRY_FOLDER = "original/"
    private const val BUFFER_SIZE_BYTES = 8192

    fun buildZipFileName(sessionId: String, isDemo: Boolean = false): String =
        DemoExportLabeling.zipFileName(sessionId, isDemo)

    fun formatSuccessMessage(result: SessionZipExportResult): String {
        val countLabel = if (result.exportedCount == 1) "1 original image" else "${result.exportedCount} original images"
        val base = "Saved $countLabel to Downloads/RoadLens/${result.fileName}."
        return if (result.skippedCount > 0) {
            val skipLabel = if (result.skippedCount == 1) "1 missing or invalid image" else "${result.skippedCount} missing or invalid images"
            "$base ($skipLabel skipped.)"
        } else {
            base
        }
    }

    fun formatNoImagesError(skippedCount: Int): String =
        if (skippedCount > 0) {
            "No readable original images found for this session ($skippedCount missing or invalid)."
        } else {
            "No original evidence images are available for this session."
        }

    fun prepare(
        sessionId: String,
        events: List<DetectionEventEntity>,
        imageValidator: (File) -> Boolean = ::isValidReadableImage
    ): PreparedOriginalImages {
        val sessionEvents = events
            .asSequence()
            .filter { it.sessionId == sessionId }
            .sortedWith(compareBy<DetectionEventEntity> { it.capturedAt }.thenBy { it.eventId })

        val seenCanonicalPaths = HashSet<String>()
        val usedEntryNames = HashSet<String>()
        val validFiles = mutableListOf<PreparedOriginalImage>()
        var skippedCount = 0

        for (event in sessionEvents) {
            val rawPath = event.originalEvidencePath?.trim()?.takeIf { it.isNotEmpty() }
            if (rawPath == null) {
                skippedCount++
                continue
            }
            val file = File(rawPath)
            val canonicalPath = runCatching { file.canonicalPath }.getOrElse { file.absolutePath }
            if (!seenCanonicalPaths.add(canonicalPath)) {
                continue
            }
            if (!imageValidator(file)) {
                skippedCount++
                continue
            }
            val entryName = allocateUniqueEntryName(file.name, usedEntryNames)
            validFiles.add(PreparedOriginalImage(file = file, entryName = entryName))
        }

        return PreparedOriginalImages(validFiles = validFiles, skippedCount = skippedCount)
    }

    fun writePreparedZip(
        prepared: PreparedOriginalImages,
        outputStream: OutputStream,
        checkCancelled: () -> Unit = {}
    ): Int = writePreparedZip(
        prepared = prepared,
        outputStream = outputStream,
        isDemo = false,
        sessionId = "",
        checkCancelled = checkCancelled
    )

    fun writePreparedZip(
        prepared: PreparedOriginalImages,
        outputStream: OutputStream,
        isDemo: Boolean,
        sessionId: String = "",
        checkCancelled: () -> Unit = {}
    ): Int {
        val buffer = ByteArray(BUFFER_SIZE_BYTES)
        val zipOut = ZipOutputStream(BufferedOutputStream(outputStream))
        var exportedCount = 0

        for (item in prepared.validFiles) {
            checkCancelled()
            val file = item.file
            if (!file.exists() || !file.isFile || !file.canRead() || file.length() <= 0L) {
                continue
            }
            FileInputStream(file).use { input ->
                zipOut.putNextEntry(ZipEntry(item.entryName))
                try {
                    while (true) {
                        checkCancelled()
                        val bytesRead = input.read(buffer)
                        if (bytesRead <= 0) break
                        zipOut.write(buffer, 0, bytesRead)
                    }
                } finally {
                    zipOut.closeEntry()
                }
            }
            exportedCount++
        }

        if (exportedCount == 0) {
            throw IllegalStateException(formatNoImagesError(prepared.validFiles.size + prepared.skippedCount))
        }
        if (isDemo) {
            checkCancelled()
            zipOut.putNextEntry(ZipEntry(DemoExportLabeling.DEMO_README_ENTRY_NAME))
            try {
                zipOut.write(DemoExportLabeling.buildZipDemoReadme(sessionId).toByteArray(Charsets.UTF_8))
            } finally {
                zipOut.closeEntry()
            }
        }
        zipOut.finish()
        zipOut.flush()
        return exportedCount
    }

    internal fun isValidReadableImage(file: File): Boolean {
        if (!file.exists() || !file.isFile || !file.canRead() || file.length() <= 0L) {
            return false
        }
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        runCatching { BitmapFactory.decodeFile(file.absolutePath, bounds) }.getOrNull()
        return bounds.outWidth > 0 && bounds.outHeight > 0
    }

    private fun allocateUniqueEntryName(rawFileName: String, usedEntryNames: MutableSet<String>): String {
        val sanitized = rawFileName
            .substringAfterLast('/')
            .substringAfterLast('\\')
            .replace(Regex("[^A-Za-z0-9._-]"), "_")
            .takeIf { it.isNotBlank() && it != "." && it != ".." }
            ?: "image.jpg"

        val baseCandidate = "$ENTRY_FOLDER$sanitized"
        if (usedEntryNames.add(baseCandidate)) return baseCandidate

        val dotIdx = sanitized.lastIndexOf('.')
        val stem = if (dotIdx > 0) sanitized.substring(0, dotIdx) else sanitized
        val ext = if (dotIdx > 0) sanitized.substring(dotIdx) else ""
        var suffix = 2
        while (true) {
            val candidate = "$ENTRY_FOLDER${stem}_$suffix$ext"
            if (usedEntryNames.add(candidate)) return candidate
            suffix++
        }
    }
}
