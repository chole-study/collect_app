package com.lab.ringcollect.feature.export

import com.lab.ringcollect.core.db.RingCollectDatabase
import com.lab.ringcollect.core.model.PrivacyAuditLog
import com.lab.ringcollect.core.model.repo.UploadStatus
import com.lab.ringcollect.feature.export.upload.UploadWorkScheduler
import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.io.InputStream
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.withLock

interface LegacyPublicExports {
    fun zipCandidates(): List<String>
    /** Must revalidate ownership, directory and extension before deleting. */
    fun removeZip(uri: String): Boolean
}

data class LegacyCleanupResult(val attempted: Int, val failed: Int)

@Singleton
class LegacyPlainExportCleaner(
    private val db: RingCollectDatabase,
    private val scheduler: UploadWorkScheduler,
    private val publicExports: LegacyPublicExports,
    private val filesDir: File,
    private val audit: PrivacyAuditLog = PrivacyAuditLog.None,
    private val delete: (File) -> Boolean = { it.delete() },
) {
    @Inject constructor(db: RingCollectDatabase, scheduler: UploadWorkScheduler,
        publicExports: MediaStoreLegacyExports, @ApplicationContext context: Context, audit: PrivacyAuditLog,
    ) : this(db, scheduler, publicExports, context.filesDir, audit)

    suspend fun clean(): LegacyCleanupResult = ExportFileGate.mutex.withLock { cleanLocked() }

    private suspend fun cleanLocked(): LegacyCleanupResult = withContext(Dispatchers.IO) {
        var attempted = 0
        var failed = 0
        suspend fun attempt(action: suspend () -> Boolean) {
            attempted++
            try { if (!action()) failed++ }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { failed++ }
        }
        try {
            // v8 migration invalidates every pre-upgrade record, including encrypted RCEs.
            // Also catch ZIP records that were not produced by the current exporter.
            val records = db.exportRecordDao().allRecords()
            val invalid = records.filter { it.uploadStatus == UploadStatus.NEEDS_REEXPORT || it.fileName.endsWith(".zip", true) }
            for (record in invalid) attempt {
                db.exportRecordDao().invalidate(record.id)
                scheduler.cancel(record.id)
                true
            }
            val privateRoot = filesDir.canonicalFile
            val exports = File(filesDir, "exports")
            attempt {
                require(exports.canonicalFile.parentFile == privateRoot && exports.canonicalFile.name == "exports")
                if (exports.exists()) {
                    val candidates = checkNotNull(exports.listFiles())
                    for (file in candidates.filter { it.name.endsWith(".zip", true) }) attempt {
                        require(file.canonicalFile.parentFile == exports.canonicalFile)
                        require(file.isFile)
                        if (file.inputStream().use(::hasRceMagic)) true
                        else delete(file) && !file.exists()
                    }
                }
                true
            }
            attempt {
                for (file in checkNotNull(filesDir.listFiles()).filter { it.name.startsWith("export_tmp_") }) attempt {
                    require(file.canonicalFile.parentFile == privateRoot && file.isFile)
                    if (file.inputStream().use(::hasRceMagic)) true
                    else delete(file) && !file.exists()
                }
                true
            }
            val publicCandidates = linkedSetOf<String>()
            attempt { publicCandidates += publicExports.zipCandidates(); true }
            // Saved URIs are hints only: the provider adapter re-checks directory, owner and name.
            publicCandidates += invalid.mapNotNull { it.savedPath }.filter { it.startsWith("content://media/") }
            for (uri in publicCandidates) attempt { publicExports.removeZip(uri) }
        } finally {
            audit.record(PrivacyAuditLog.Event.LEGACY_EXPORT_CLEANUP, attempted, failed)
        }
        LegacyCleanupResult(attempted, failed)
    }
}

internal fun hasRceMagic(input: InputStream): Boolean =
    input.read() == 'R'.code && input.read() == 'C'.code && input.read() == 'E'.code
