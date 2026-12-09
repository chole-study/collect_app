package com.lab.ringcollect.source.ouracapture.store

import android.content.Context
import com.lab.ringcollect.core.model.CaptureFileRef
import com.lab.ringcollect.source.ouracapture.verify.CaptureArchiveVerifier
import com.lab.ringcollect.source.ouracapture.verify.CaptureArchiveVerifier.Companion.isAppendablePath
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.io.FileOutputStream
import java.util.UUID
import java.util.Base64
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 将采集文件正文写入 `filesDir/oura_capture/`；索引经 [CaptureFileIndex] 持久化。
 */
@Singleton
class FileCaptureStore @Inject constructor(
    @ApplicationContext private val context: Context,
    private val index: CaptureFileIndex,
) : CaptureStore {
    private val rootDir = File(context.filesDir, "oura_capture")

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
    ): CaptureSaveResult = error("Enrollment context required")

    override suspend fun saveIncremental(
        deviceId: Long,
        manifestSha256: String,
        verified: CaptureArchiveVerifier.Result.Success,
        enrollmentId: Long,
    ): CaptureSaveResult {
        require(enrollmentId > 0)
        val eligible = index.canOwnSource(enrollmentId, deviceId)
        if (index.wasManifestImportedOwned(enrollmentId, manifestSha256)) {
            return CaptureSaveResult(idempotent = true, newFiles = emptyList(), quarantined = !eligible)
        }

        rootDir.mkdirs()
        val newRefs = mutableListOf<CaptureFileRef>()
        val rewritten = mutableListOf<String>()
        val now = System.currentTimeMillis()
        val importDir = "$enrollmentId/${UUID.randomUUID()}"

        for (file in verified.dataFiles) {
            val bleSnapshot = file.relativePath == "device/codex_ble/events.tsv" || file.relativePath == "device/codex_ble/payloads.bin"
            if (!bleSnapshot && index.byShaOwned(enrollmentId, file.relativePath, file.sha256) != null) continue

            val previous = index.latestOwned(enrollmentId, file.relativePath)
            if (!bleSnapshot && previous != null && previous.sha256 == file.sha256) continue

            val version = index.nextGlobalVersion(file.relativePath)
            var appendOf: Int? = null
            if (previous != null && previous.sha256 != file.sha256) {
                if (isAppendablePath(file.relativePath)) {
                    val prevFile = File(rootDir, previous.localPath)
                    val prevBytes = if (prevFile.isFile) prevFile.readBytes() else ByteArray(0)
                    if (file.content.size >= prevBytes.size &&
                        file.content.copyOfRange(0, prevBytes.size).contentEquals(prevBytes)
                    ) {
                        appendOf = previous.version
                    } else {
                        rewritten.add(file.relativePath)
                    }
                }
            }

            val escaped = Base64.getUrlEncoder().withoutPadding().encodeToString(file.relativePath.toByteArray(Charsets.UTF_8))
            val localPath = "$importDir/$escaped@v$version"
            val local = File(rootDir, localPath)
            local.parentFile!!.mkdirs()
            check(local.createNewFile())
            FileOutputStream(local).use { out -> out.write(file.content); out.flush(); out.fd.sync() }

            val ref = CaptureFileRef(
                deviceId = deviceId,
                relativePath = file.relativePath,
                version = version,
                localPath = localPath,
                bytes = file.bytes,
                sha256 = file.sha256,
                appendOfVersion = appendOf,
                enrollmentId = enrollmentId,
                exportEligible = eligible,
            )
            try { index.recordFile(ref, now) } catch (t: Throwable) { local.delete(); throw t }
            newRefs.add(ref)
        }

        index.markManifestImportedOwned(enrollmentId, manifestSha256)
        return CaptureSaveResult(idempotent = false, newFiles = newRefs, rewrittenPaths = rewritten, quarantined = !eligible)
    }
}
