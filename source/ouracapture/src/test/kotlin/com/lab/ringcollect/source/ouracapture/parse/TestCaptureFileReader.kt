package com.lab.ringcollect.source.ouracapture.parse

import com.lab.ringcollect.core.model.CaptureFileRef
import com.lab.ringcollect.source.ouracapture.store.InMemoryCaptureFileIndex

internal class TestCaptureFileReader(
    private val bytes: Map<String, ByteArray>,
) : CaptureFileReader {
    override fun relatedBytes(anchor: CaptureFileRef, relativePath: String): ByteArray? =
        index.allFiles().filter { it.enrollmentId == anchor.enrollmentId && it.relativePath == relativePath && it.version <= anchor.version }
            .maxByOrNull { it.version }?.let { bytes[it.localPath] }
    override fun latestBytes(enrollmentId: Long, relativePath: String): ByteArray? =
        index.latestOwned(enrollmentId, relativePath)?.let { bytes[it.localPath] }
    private val index = InMemoryCaptureFileIndex()

    fun seed(ref: CaptureFileRef, content: ByteArray) {
        index.recordFile(ref, 0L)
        (bytes as? MutableMap)?.set(ref.localPath, content)
    }

    override fun readBytes(file: CaptureFileRef): ByteArray =
        bytes[file.localPath] ?: error("missing ${file.localPath}")

    override fun readBytes(relativePath: String, version: Int): ByteArray? {
        val ref = index.allFiles().firstOrNull { it.relativePath == relativePath && it.version == version }
            ?: return null
        return bytes[ref.localPath]
    }

    override fun latestBytes(relativePath: String): ByteArray? {
        val ref = index.latestVersion(relativePath) ?: return null
        return bytes[ref.localPath]
    }

    fun registerLatest(relativePath: String, ref: CaptureFileRef, content: ByteArray) {
        index.recordFile(ref, 0L)
        put(ref, content)
    }

    fun put(ref: CaptureFileRef, content: ByteArray) {
        @Suppress("UNCHECKED_CAST")
        (bytes as MutableMap)[ref.localPath] = content
    }
}

internal fun ref(path: String, version: Int = 1, local: String = path.replace('/', '_') + "@v$version") =
    CaptureFileRef(
        deviceId = 1L,
        relativePath = path,
        version = version,
        localPath = local,
        bytes = 0,
        sha256 = "test",
        enrollmentId = 1,
        exportEligible = true,
    )
