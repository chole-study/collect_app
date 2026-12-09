package com.lab.ringcollect.source.ouracapture.parse

import android.content.Context
import com.lab.ringcollect.core.model.CaptureFileRef
import com.lab.ringcollect.source.ouracapture.store.CaptureFileIndex
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

/** 从本地 `filesDir/oura_capture/` 读取已入库的采集文件。 */
interface CaptureFileReader {
    fun readBytes(file: CaptureFileRef): ByteArray
    fun readBytes(relativePath: String, version: Int): ByteArray?
    /** Related files must be from the same immutable import directory, never latest-by-path. */
    fun relatedBytes(anchor: CaptureFileRef, relativePath: String): ByteArray? = null
    fun latestBytes(relativePath: String): ByteArray?
    fun latestBytes(enrollmentId: Long, relativePath: String): ByteArray? = null
}

@Singleton
class FileCaptureFileReader @Inject constructor(
    @ApplicationContext context: Context,
    private val index: CaptureFileIndex,
) : CaptureFileReader {
    private val root = File(context.filesDir, "oura_capture")

    override fun readBytes(file: CaptureFileRef): ByteArray =
        File(root, file.localPath).also {
            require(file.enrollmentId > 0 && file.exportEligible && file.localPath.startsWith("${file.enrollmentId}/"))
            require(it.canonicalPath.startsWith(root.canonicalPath + File.separator))
        }.readBytes()

    override fun readBytes(relativePath: String, version: Int): ByteArray? {
        val ref = index.allFiles().firstOrNull { it.relativePath == relativePath && it.version == version }
            ?: return null
        return readBytes(ref)
    }

    override fun relatedBytes(anchor: CaptureFileRef, relativePath: String): ByteArray? {
        if (anchor.enrollmentId <= 0 || !anchor.exportEligible) return null
        val snapshot = anchor.localPath.substringBeforeLast('/', "")
        if (snapshot.isBlank()) return null
        val ref = index.allFiles().singleOrNull {
            it.enrollmentId == anchor.enrollmentId && it.deviceId == anchor.deviceId && it.exportEligible &&
                it.relativePath == relativePath && it.localPath.substringBeforeLast('/', "") == snapshot
        } ?: return null
        return readBytes(ref)
    }

    override fun latestBytes(relativePath: String): ByteArray? {
        return null // An unscoped companion payload must never be read in production.
    }

    override fun latestBytes(enrollmentId: Long, relativePath: String): ByteArray? {
        if (enrollmentId <= 0) return null
        val ref = index.latestOwned(enrollmentId, relativePath)?.takeIf { it.exportEligible } ?: return null
        return readBytes(ref)
    }
}
