package com.roadlens.app.data.storage

import android.content.Context
import android.graphics.Bitmap
import com.roadlens.app.ai.YoloAnnotationDrawer
import com.roadlens.app.domain.model.RoadDetection
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.util.UUID

/**
 * Result containing paths to the paired original and annotated evidence images.
 */
data class EvidencePaths(
    val annotatedPath: String,
    val originalPath: String
)

/**
 * Abstraction for offline visual evidence storage and safe cleanup.
 */
interface EvidenceStorage {
    suspend fun saveDetectionEvidence(
        sessionId: String,
        frameBitmap: Bitmap,
        detections: List<RoadDetection>,
        timestampMs: Long
    ): EvidencePaths?

    suspend fun deleteEvidence(paths: EvidencePaths?)

    suspend fun deleteSessionEvidence(sessionId: String, extraFilePaths: List<String> = emptyList())
}

/**
 * Persists paired original and annotated defect evidence images into app-specific internal storage.
 * Treats original and annotated writes as an atomic unit, cleaning up partial files on any failure.
 * Strictly under 200 lines per project engineering rules.
 */
class LocalEvidenceStorage(
    private val rootDir: File,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val annotateBitmap: (Bitmap, List<RoadDetection>) -> Bitmap = { bmp, dets ->
        YoloAnnotationDrawer().drawDetections(bmp, dets)
    },
    private val bitmapWriter: (Bitmap, File) -> Boolean = { bmp, file ->
        FileOutputStream(file).use { out ->
            bmp.compress(Bitmap.CompressFormat.JPEG, 90, out)
        }
    }
) : EvidenceStorage {

    constructor(context: Context) : this(File(context.filesDir, "evidence"))

    override suspend fun saveDetectionEvidence(
        sessionId: String,
        frameBitmap: Bitmap,
        detections: List<RoadDetection>,
        timestampMs: Long
    ): EvidencePaths? {
        if (detections.isEmpty() || frameBitmap.isRecycled) return null
        return saveEvidenceFiles(
            sessionId = sessionId,
            timestampMs = timestampMs,
            writeOriginal = { file -> writeBitmap(frameBitmap, file) },
            writeAnnotated = { file ->
                var annotatedBitmap: Bitmap? = null
                try {
                    annotatedBitmap = annotateBitmap(frameBitmap, detections)
                    writeBitmap(annotatedBitmap, file)
                } finally {
                    if (annotatedBitmap != null && annotatedBitmap !== frameBitmap && !annotatedBitmap.isRecycled) {
                        annotatedBitmap.recycle()
                    }
                }
            }
        )
    }

    internal suspend fun saveEvidenceFiles(
        sessionId: String,
        timestampMs: Long,
        writeOriginal: (File) -> Boolean,
        writeAnnotated: (File) -> Boolean
    ): EvidencePaths? = withContext(ioDispatcher) {
        val safeSession = sanitizeSegment(sessionId.ifBlank { "default" })
        val sessionDir = File(rootDir, safeSession)
        val token = "${timestampMs}_${UUID.randomUUID().toString().replace("-", "").take(12)}"
        val originalFile = File(sessionDir, "orig_$token.jpg")
        val annotatedFile = File(sessionDir, "ann_$token.jpg")

        try {
            if (!sessionDir.exists() && !sessionDir.mkdirs()) {
                return@withContext null
            }
            if (!writeOriginal(originalFile) || !originalFile.exists() || originalFile.length() <= 0L) {
                deleteQuietly(originalFile)
                return@withContext null
            }
            if (!writeAnnotated(annotatedFile) || !annotatedFile.exists() || annotatedFile.length() <= 0L) {
                deleteQuietly(originalFile)
                deleteQuietly(annotatedFile)
                return@withContext null
            }
            EvidencePaths(
                annotatedPath = annotatedFile.absolutePath,
                originalPath = originalFile.absolutePath
            )
        } catch (e: CancellationException) {
            deleteQuietly(originalFile)
            deleteQuietly(annotatedFile)
            throw e
        } catch (_: Throwable) {
            deleteQuietly(originalFile)
            deleteQuietly(annotatedFile)
            null
        }
    }

    override suspend fun deleteEvidence(paths: EvidencePaths?) {
        if (paths == null) return
        withContext(ioDispatcher) {
            deleteQuietly(File(paths.originalPath))
            deleteQuietly(File(paths.annotatedPath))
        }
    }

    override suspend fun deleteSessionEvidence(sessionId: String, extraFilePaths: List<String>) {
        withContext(ioDispatcher) {
            extraFilePaths.forEach { path ->
                runCatching { File(path).delete() }
            }
            val safeSession = sanitizeSegment(sessionId.ifBlank { "default" })
            val sessionDir = File(rootDir, safeSession)
            runCatching {
                if (sessionDir.exists()) {
                    sessionDir.deleteRecursively()
                }
            }
        }
    }

    private fun writeBitmap(bitmap: Bitmap, target: File): Boolean {
        val ok = bitmapWriter(bitmap, target)
        return ok && target.exists() && target.length() > 0L
    }

    private fun deleteQuietly(file: File) {
        runCatching {
            if (file.exists()) file.delete()
        }
    }

    private fun sanitizeSegment(raw: String): String =
        raw.replace(Regex("[^A-Za-z0-9._-]"), "_")
}
