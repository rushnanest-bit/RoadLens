package com.roadlens.app.data.storage

import android.content.Context
import android.graphics.Bitmap
import com.roadlens.app.ai.YoloAnnotationDrawer
import com.roadlens.app.domain.model.RoadDetection
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.util.UUID

/**
 * Isolated temporary evidence storage dedicated to Demo Mode runs under `filesDir/demo_evidence/<demoRunId>/`.
 * Never accesses or modifies production `filesDir/evidence/` storage and guards against path traversal.
 */
class DemoEvidenceStorage internal constructor(
    private val demoEvidenceRootDir: File,
    demoRunId: String = UUID.randomUUID().toString(),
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

    private val lifecycle = DemoStorageLifecycle()

    val demoRunId: String = DemoEvidenceStorageHelpers.sanitizeRunId(demoRunId)
    val runDir: File = File(demoEvidenceRootDir, this.demoRunId)

    constructor(context: Context, demoRunId: String = UUID.randomUUID().toString()) : this(
        demoEvidenceRootDir = File(context.filesDir, DEMO_EVIDENCE_FOLDER),
        demoRunId = demoRunId
    )

    internal fun markRetired() = lifecycle.retire()
    internal fun isRetired(): Boolean = lifecycle.isRetired()

    override suspend fun saveDetectionEvidence(
        sessionId: String,
        frameBitmap: Bitmap,
        detections: List<RoadDetection>,
        timestampMs: Long
    ): EvidencePaths? {
        lifecycle.ensureActive()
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
        lifecycle.ensureActive()
        if (!DemoEvidenceStorageHelpers.isStrictlyWithin(runDir, demoEvidenceRootDir)) return@withContext null
        val safeSession = DemoEvidenceStorageHelpers.sanitizeSegment(sessionId.ifBlank { "default" })
        val sessionDir = File(runDir, safeSession)
        if (!DemoEvidenceStorageHelpers.isStrictlyWithin(sessionDir, runDir)) return@withContext null

        val token = "${timestampMs}_${UUID.randomUUID().toString().replace("-", "").take(12)}"
        val originalTemp = File(sessionDir, "orig_$token.tmp")
        val annotatedTemp = File(sessionDir, "ann_$token.tmp")
        val originalFile = File(sessionDir, "orig_$token.jpg")
        val annotatedFile = File(sessionDir, "ann_$token.jpg")
        var committed = false

        try {
            lifecycle.ensureActive()
            if (!sessionDir.exists() && !sessionDir.mkdirs()) return@withContext null
            if (!writeOriginal(originalTemp) || !originalTemp.exists() || originalTemp.length() <= 0L) {
                return@withContext null
            }
            lifecycle.ensureActive()
            if (!writeAnnotated(annotatedTemp) || !annotatedTemp.exists() || annotatedTemp.length() <= 0L) {
                return@withContext null
            }
            lifecycle.ensureActive()
            if (!originalTemp.renameTo(originalFile) || !annotatedTemp.renameTo(annotatedFile)) {
                return@withContext null
            }
            if (!originalFile.exists() || originalFile.length() <= 0L || !annotatedFile.exists() || annotatedFile.length() <= 0L) {
                return@withContext null
            }
            committed = true
            EvidencePaths(annotatedPath = annotatedFile.absolutePath, originalPath = originalFile.absolutePath)
        } catch (e: CancellationException) {
            throw e
        } catch (e: DemoStorageRetiredException) {
            throw e
        } catch (_: Throwable) {
            null
        } finally {
            withContext(NonCancellable) {
                DemoEvidenceStorageHelpers.deleteQuietly(originalTemp)
                DemoEvidenceStorageHelpers.deleteQuietly(annotatedTemp)
                if (!committed) {
                    DemoEvidenceStorageHelpers.deleteQuietly(originalFile)
                    DemoEvidenceStorageHelpers.deleteQuietly(annotatedFile)
                }
            }
        }
    }

    fun resolveEvidenceFile(path: String?): File? {
        if (path.isNullOrBlank()) return null
        val candidate = File(path)
        if (!DemoEvidenceStorageHelpers.isStrictlyWithin(candidate, runDir)) return null
        if (!candidate.exists() || !candidate.isFile || candidate.length() <= 0L) return null
        return candidate
    }

    suspend fun readEvidenceBytes(path: String?): ByteArray? = withContext(ioDispatcher) {
        val file = resolveEvidenceFile(path) ?: return@withContext null
        runCatching { file.readBytes() }.getOrNull()
    }

    override suspend fun deleteEvidence(paths: EvidencePaths?) {
        if (paths == null) return
        withContext(ioDispatcher) {
            deleteWithinRunDir(paths.originalPath)
            deleteWithinRunDir(paths.annotatedPath)
        }
    }

    override suspend fun deleteSessionEvidence(sessionId: String, extraFilePaths: List<String>) {
        withContext(ioDispatcher) {
            extraFilePaths.forEach { deleteWithinRunDir(it) }
            val safeSession = DemoEvidenceStorageHelpers.sanitizeSegment(sessionId.ifBlank { "default" })
            val sessionDir = File(runDir, safeSession)
            if (DemoEvidenceStorageHelpers.isStrictlyWithin(sessionDir, runDir) && sessionDir.exists()) {
                runCatching { sessionDir.deleteRecursively() }
            }
        }
    }

    suspend fun cleanupDemoRun(): Boolean = withContext(ioDispatcher) {
        if (!DemoEvidenceStorageHelpers.isStrictlyWithin(runDir, demoEvidenceRootDir)) return@withContext false
        if (!runDir.exists()) return@withContext true
        runCatching { runDir.deleteRecursively() }.getOrDefault(false)
    }

    private fun deleteWithinRunDir(path: String?) {
        if (path.isNullOrBlank()) return
        val file = File(path)
        if (DemoEvidenceStorageHelpers.isStrictlyWithin(file, runDir)) {
            DemoEvidenceStorageHelpers.deleteQuietly(file)
        }
    }

    private fun writeBitmap(bitmap: Bitmap, target: File): Boolean {
        val ok = bitmapWriter(bitmap, target)
        return ok && target.exists() && target.length() > 0L
    }

    companion object {
        const val DEMO_EVIDENCE_FOLDER = "demo_evidence"
    }
}
