package com.lab.ringcollect.feature.export.upload

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.workDataOf
import dagger.hilt.android.qualifiers.ApplicationContext
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class UploadWorkScheduler @Inject constructor(
    @ApplicationContext private val context: Context,
    private val uploadPreferences: UploadPreferences,
) {
    suspend fun cancel(exportId: Long) = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        WorkManager.getInstance(context).cancelUniqueWork("${ExportUploadWorker.UNIQUE_PREFIX}$exportId")
            .result.get(30, TimeUnit.SECONDS)
        Unit
    }

    fun enqueue(exportId: Long, zipPath: String, manifestJson: String) {
        val network = if (uploadPreferences.wifiOnly()) {
            NetworkType.UNMETERED
        } else {
            NetworkType.CONNECTED
        }
        val constraints = Constraints.Builder().setRequiredNetworkType(network).build()
        val request = OneTimeWorkRequestBuilder<ExportUploadWorker>()
            .setConstraints(constraints)
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
            .setInputData(
                workDataOf(
                    ExportUploadWorker.KEY_EXPORT_ID to exportId,
                    ExportUploadWorker.KEY_ZIP_PATH to zipPath,
                    ExportUploadWorker.KEY_MANIFEST_JSON to manifestJson,
                ),
            )
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork(
            "${ExportUploadWorker.UNIQUE_PREFIX}$exportId",
            ExistingWorkPolicy.KEEP,
            request,
        )
    }
}
