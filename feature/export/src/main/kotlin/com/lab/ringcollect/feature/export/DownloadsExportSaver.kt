package com.lab.ringcollect.feature.export

import android.content.ContentValues
import android.content.Context
import android.os.Environment
import android.provider.MediaStore
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

interface ExportSaver {
    suspend fun saveZip(zipFile: File, displayName: String): String
}

@Singleton
class DownloadsExportSaver @Inject constructor(
    @ApplicationContext private val context: Context,
) : ExportSaver {

    override suspend fun saveZip(zipFile: File, displayName: String): String {
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, displayName)
            put(
                MediaStore.MediaColumns.MIME_TYPE,
                if (displayName.endsWith(".rce", ignoreCase = true)) "application/octet-stream" else "application/zip",
            )
            put(MediaStore.MediaColumns.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/RingCollect")
        }
        val resolver = context.contentResolver
        val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: error("无法写入 Download/RingCollect")
        resolver.openOutputStream(uri).use { out ->
            requireNotNull(out)
            zipFile.inputStream().use { it.copyTo(out) }
        }
        return uri.toString()
    }
}
