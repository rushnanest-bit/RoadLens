package com.roadlens.app.data.storage

import java.io.File

/**
 * Thrown when a new write operation targets a retired [DemoEvidenceStorage].
 */
class DemoStorageRetiredException(
    message: String = "Demo evidence storage has been retired and can no longer accept new writes."
) : IllegalStateException(message)

internal class DemoStorageLifecycle {
    private val lock = Any()
    private var retired: Boolean = false

    fun retire() {
        synchronized(lock) { retired = true }
    }

    fun isRetired(): Boolean = synchronized(lock) { retired }

    fun ensureActive() {
        synchronized(lock) {
            if (retired) throw DemoStorageRetiredException()
        }
    }
}

internal object DemoEvidenceStorageHelpers {
    fun isStrictlyWithin(candidate: File, parentDir: File): Boolean {
        val parentPath = runCatching { parentDir.canonicalFile.toPath().normalize() }.getOrNull() ?: return false
        val candidatePath = runCatching { candidate.canonicalFile.toPath().normalize() }.getOrNull() ?: return false
        return candidatePath != parentPath && candidatePath.startsWith(parentPath)
    }

    fun deleteQuietly(file: File) {
        runCatching { if (file.exists()) file.delete() }
    }

    fun sanitizeSegment(raw: String): String =
        raw.replace(Regex("[^A-Za-z0-9._-]"), "_")
            .takeIf { it.isNotBlank() && it != "." && it != ".." }
            ?: "default"

    fun sanitizeRunId(raw: String): String {
        val cleaned = raw.replace(Regex("[^A-Za-z0-9_-]"), "_").trim('_')
        return cleaned.ifBlank { "demo_run" }
    }
}
