package com.lab.ringcollect.feature.export.crypto

import com.lab.ringcollect.core.db.entity.ExportRecordEntity
import com.lab.ringcollect.core.model.repo.UploadStatus
import java.io.DataInputStream
import java.io.File
import java.security.MessageDigest

/** A WorkManager input path is not authority to upload arbitrary or legacy plaintext files. */
object RceUploadSafety {
    fun accepts(record: ExportRecordEntity, file: File, filesDir: File): Boolean = try {
        val root = File(filesDir, "exports").canonicalFile
        val candidate = file.canonicalFile
        if (record.enrollmentId <= 0 || record.uploadStatus == UploadStatus.NEEDS_REEXPORT ||
            !record.fileName.endsWith(".rce", ignoreCase = true) ||
            !candidate.name.endsWith(".rce", ignoreCase = true) || candidate.parentFile != root ||
            !candidate.isFile || candidate.length() != record.bytes ||
            candidate.length() < RceFormat.HEADER_SIZE + RceFormat.GCM_TAG_BITS / 8
        ) false else {
            val digest = MessageDigest.getInstance("SHA-256")
            DataInputStream(candidate.inputStream()).use { input ->
                val header = ByteArray(RceFormat.HEADER_SIZE)
                input.readFully(header)
                RceFormat.readHeader(header)
                digest.update(header)
                val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    digest.update(buffer, 0, count)
                }
            }
            digest.digest().joinToString("") { "%02x".format(it) }.equals(record.sha256, ignoreCase = true)
        }
    } catch (_: Exception) { false }
}
