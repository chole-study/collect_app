package com.lab.ringcollect.source.ouracapture.store

import com.lab.ringcollect.core.model.CaptureFileRef
import com.lab.ringcollect.source.ouracapture.verify.CaptureArchiveVerifier
import com.lab.ringcollect.source.ouracapture.verify.CaptureArchiveVerifier.Companion.isAppendablePath

/** 单元测试用的内存实现。 */
class InMemoryCaptureStore(
    private val index: InMemoryCaptureFileIndex = InMemoryCaptureFileIndex(),
) : CaptureStore {
    private val bytesByLocalPath = mutableMapOf<String, ByteArray>()

    override fun wasManifestImported(manifestSha256: String): Boolean =
        index.wasManifestImported(manifestSha256)

    override fun latestVersion(relativePath: String): CaptureFileRef? =
        index.latestVersion(relativePath)

    override fun findByPathAndSha256(relativePath: String, sha256: String): CaptureFileRef? =
        index.findByPathAndSha256(relativePath, sha256)

    override suspend fun saveIncremental(
        deviceId: Long,
        manifestSha256: String,
        verified: CaptureArchiveVerifier.Result.Success,
    ): CaptureSaveResult {
        if (index.wasManifestImported(manifestSha256)) {
            return CaptureSaveResult(idempotent = true, newFiles = emptyList())
        }

        val newRefs = mutableListOf<CaptureFileRef>()
        val rewritten = mutableListOf<String>()

        for (file in verified.dataFiles) {
            if (index.findByPathAndSha256(file.relativePath, file.sha256) != null) continue

            val previous = index.latestVersion(file.relativePath)
            val (version, appendOf) = if (previous == null) {
                1 to null
            } else {
                if (previous.sha256 == file.sha256) continue
                val next = previous.version + 1
                var append: Int? = null
                if (isAppendablePath(file.relativePath)) {
                    val prevBytes = bytesByLocalPath[previous.localPath] ?: ByteArray(0)
                    if (file.content.size >= prevBytes.size &&
                        file.content.copyOfRange(0, prevBytes.size).contentEquals(prevBytes)
                    ) {
                        append = previous.version
                    } else {
                        rewritten.add(file.relativePath)
                    }
                }
                next to append
            }

            val localPath = "${file.relativePath}@v$version"
            bytesByLocalPath[localPath] = file.content
            val ref = CaptureFileRef(
                deviceId = deviceId,
                relativePath = file.relativePath,
                version = version,
                localPath = localPath,
                bytes = file.bytes,
                sha256 = file.sha256,
                appendOfVersion = appendOf,
            )
            index.recordFile(ref, System.currentTimeMillis())
            newRefs.add(ref)
        }

        index.markManifestImported(manifestSha256)
        return CaptureSaveResult(idempotent = false, newFiles = newRefs, rewrittenPaths = rewritten)
    }

    fun allFiles(): List<CaptureFileRef> = index.allFiles()
}
