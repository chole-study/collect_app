package com.lab.ringcollect

import java.io.File
import com.lab.ringcollect.core.model.PrivacyAuditLog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Owns only cache/lh_capture. Cold-start recovery also covers process death before a callback. */
class CameraCaptureFiles(
    private val cacheDir: File,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val read: (File) -> ByteArray = { it.readBytes() },
    private val delete: (File) -> Boolean = { it.delete() },
    private val audit: PrivacyAuditLog = PrivacyAuditLog.None,
) {
    data class CleanupCounts(val deleted: Int, val failed: Int)

    private fun root(): File = File(cacheDir, "lh_capture").canonicalFile.also {
        require(it.parentFile == cacheDir.canonicalFile && it.name == "lh_capture")
    }

    private fun owned(path: String): File? = try {
        File(path).canonicalFile.takeIf { it != root() && it.toPath().startsWith(root().toPath()) }
    } catch (_: Exception) { null }

    fun newCapture(): File {
        val dir = root()
        check(dir.isDirectory || dir.mkdirs())
        return File.createTempFile("lh_", ".jpg", dir)
    }

    fun cleanColdStart(): CleanupCounts {
        var deleted = 0
        var failed = 0
        try {
            val dir = root()
            if (dir.exists()) {
                val children = dir.listFiles()
                if (children == null) failed++ else for (child in children) {
                    fun remove(file: File) {
                        val safe = owned(file.path)
                        if (safe == null) { failed++; return }
                        if (safe.isDirectory) {
                            val nested = safe.listFiles()
                            if (nested == null) { failed++; return }
                            nested.forEach(::remove)
                        }
                        if (discard(safe.path)) deleted++ else failed++
                    }
                    remove(child)
                }
            }
        } catch (_: Exception) { failed++ }
        audit.record(PrivacyAuditLog.Event.CAMERA_TEMP_CLEANUP, deleted + failed, failed)
        return CleanupCounts(deleted, failed)
    }

    fun discard(path: String): Boolean = try {
        val file = owned(path)
        file != null && (!file.exists() || (delete(file) && !file.exists()))
    } catch (_: Exception) { false }

    fun discardAndAudit(path: String): Boolean = discard(path).also { removed ->
        audit.record(PrivacyAuditLog.Event.CAMERA_TEMP_CLEANUP, 1, if (removed) 0 else 1)
    }

    fun receive(
        scope: CoroutineScope,
        path: String,
        accepted: Boolean,
        onBytes: (ByteArray) -> Unit,
        onFailure: () -> Unit = {},
    ): Job = scope.launch(start = CoroutineStart.UNDISPATCHED) {
        // UNDISPATCHED establishes finally before entering a cancellable dispatcher,
        // even when the UI scope was already cancelled before the result arrived.
        var bytes: ByteArray? = null
        var failed = false
        try {
            bytes = withContext(io) {
                if (!accepted) null else owned(path)?.takeIf { it.isFile }?.let(read)
            }
            failed = accepted && bytes?.isEmpty() != false
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            failed = true
        } finally {
            withContext(NonCancellable + io) {
                discardAndAudit(path)
            }
        }
        ensureActive()
        if (failed) onFailure() else bytes?.takeIf { it.isNotEmpty() }?.let(onBytes)
    }

    companion object {
        fun forContext(context: android.content.Context) = CameraCaptureFiles(
            context.cacheDir,
            audit = FilePrivacyAuditLog(File(context.filesDir, "privacy_audit")),
        )
    }
}
