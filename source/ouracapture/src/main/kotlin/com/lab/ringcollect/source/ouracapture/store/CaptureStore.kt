package com.lab.ringcollect.source.ouracapture.store

import com.lab.ringcollect.core.model.CaptureFileRef
import com.lab.ringcollect.core.model.SyncError
import com.lab.ringcollect.source.ouracapture.verify.CaptureArchiveVerifier

/** 契约 §10.3 增量保存；同一 ZIP / manifest 重复导入须幂等。 */
interface CaptureStore {
    suspend fun saveIncremental(deviceId: Long, manifestSha256: String, verified: CaptureArchiveVerifier.Result.Success, enrollmentId: Long): CaptureSaveResult =
        error("Owned capture storage required")
    /** 已导入的 manifest 内容哈希（幂等键之一）。 */
    fun wasManifestImported(manifestSha256: String): Boolean

    fun latestVersion(relativePath: String): CaptureFileRef?

    fun findByPathAndSha256(relativePath: String, sha256: String): CaptureFileRef?

    /**
     * 将校验通过的归档增量写入 `filesDir/oura_capture/` 并更新索引。
     */
    suspend fun saveIncremental(
        deviceId: Long,
        manifestSha256: String,
        verified: CaptureArchiveVerifier.Result.Success,
    ): CaptureSaveResult
}

data class CaptureSaveResult(
    val idempotent: Boolean,
    val newFiles: List<CaptureFileRef>,
    /** 非前缀追加导致多版本共存的路径（应记入 sync_session.error = CAPTURE_FILE_REWRITTEN）。 */
    val rewrittenPaths: List<String> = emptyList(),
    val quarantined: Boolean = false,
) {
    /** 契约 §10.3：有重写路径时映射到 [SyncError.CAPTURE_FILE_REWRITTEN]。 */
    fun sessionError(): SyncError? =
        if (quarantined) SyncError.OWNER_BOUNDARY_REQUIRED else if (rewrittenPaths.isNotEmpty()) SyncError.CAPTURE_FILE_REWRITTEN else null
}
