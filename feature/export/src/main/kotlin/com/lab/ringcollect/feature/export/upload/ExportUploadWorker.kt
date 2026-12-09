package com.lab.ringcollect.feature.export.upload

import android.content.Context
import androidx.hilt.work.HiltWorker
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.lab.ringcollect.core.db.RingCollectDatabase
import com.lab.ringcollect.core.db.security.UploadTokenStore
import com.lab.ringcollect.core.model.repo.UploadStatus
import com.lab.ringcollect.feature.export.crypto.RceUploadSafety
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

@HiltWorker
class ExportUploadWorker @AssistedInject constructor(
    @Assisted appContext: Context,
    @Assisted params: WorkerParameters,
    private val db: RingCollectDatabase,
    private val tokenStore: UploadTokenStore,
    private val uploadClient: UploadApiClient,
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val exportId = inputData.getLong(KEY_EXPORT_ID, -1L)
        if (exportId < 0) return@withContext Result.failure()
        val record = db.exportRecordDao().getById(exportId) ?: return@withContext Result.failure()
        if (record.enrollmentId <= 0 || record.uploadStatus == UploadStatus.NEEDS_REEXPORT) return@withContext Result.failure()
        // D10 #2：令牌、服务器、被试编号都取这条导出所属入组的（当前入组或已结束的入组）。
        val current = db.participantDao().get()
        val enrollmentId = record.enrollmentId
        val (participantCode, server) = if (current != null && current.enrollmentId == enrollmentId) {
            if (current.consentAtUtcMs <= 0) return@withContext Result.failure()
            current.code to current.serverUrl
        } else {
            val h = db.participantHistoryDao().byEnrollment(enrollmentId)
            if (h == null || h.consentAtUtcMs <= 0) return@withContext Result.failure()
            h.code to h.serverUrl
        }
        if (participantCode == null || server == null) return@withContext Result.failure()
        val token = tokenStore.getToken(enrollmentId) ?: return@withContext Result.failure()
        val zipPath = inputData.getString(KEY_ZIP_PATH)
            ?: File(applicationContext.filesDir, "exports/$exportId.rce").takeIf { it.isFile }?.absolutePath
            ?: return@withContext Result.failure()
        val zip = File(zipPath)
        if (!RceUploadSafety.accepts(record, zip, applicationContext.filesDir)) return@withContext Result.failure()
        val manifest = inputData.getString(KEY_MANIFEST_JSON) ?: "{}"
        ensureActive()
        if (!updateStatus(exportId, UploadStatus.UPLOADING)) return@withContext Result.failure()
        try {
            val result = uploadClient.uploadFileResumable(
                baseUrl = server.trimEnd('/'),
                token = token,
                participant = participantCode,
                file = zip,
                zipSha256 = record.sha256,
                manifestJson = manifest,
            )
            ensureActive()
            val verified = result.status == "VERIFIED"
            if (!updateStatus(exportId, if (verified) UploadStatus.VERIFIED else UploadStatus.FAILED,
                    if (verified) System.currentTimeMillis() else null)) return@withContext Result.failure()
            if (verified) Result.success() else Result.retry()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: Exception) {
            ensureActive()
            if (e is UploadTokenInvalidException) {
                updateStatus(exportId, UploadStatus.FAILED)
                return@withContext Result.failure()
            }
            if (db.exportRecordDao().getById(exportId)?.uploadStatus == UploadStatus.NEEDS_REEXPORT)
                Result.failure() else Result.retry()
        }
    }

    /** Serialize with invalidation; never restore a stale pre-cleanup copy of a record. */
    private suspend fun updateStatus(id: Long, status: UploadStatus, uploadedAt: Long? = null): Boolean {
        val latest = db.exportRecordDao().getById(id) ?: return false
        return db.exportRecordDao().updateUploadStateIfValid(id, status, uploadedAt, latest.uploadId) == 1
    }

    companion object {
        const val KEY_EXPORT_ID = "export_id"
        const val KEY_ZIP_PATH = "zip_path"
        const val KEY_MANIFEST_JSON = "manifest_json"
        const val UNIQUE_PREFIX = "export_upload_"
    }
}
