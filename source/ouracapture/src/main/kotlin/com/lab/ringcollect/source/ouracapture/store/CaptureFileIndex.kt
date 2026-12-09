package com.lab.ringcollect.source.ouracapture.store

import com.lab.ringcollect.core.model.CaptureFileRef

/**
 * `capture_file` 表索引的抽象（D6：WP1 用 JSON 实现，WP5 接 Room 时替换本接口实现）。
 */
interface CaptureFileIndex {
    fun wasManifestImportedOwned(enrollmentId: Long, manifestSha256: String): Boolean
    fun markManifestImportedOwned(enrollmentId: Long, manifestSha256: String)
    fun canOwnSource(enrollmentId: Long, deviceId: Long): Boolean =
        enrollmentId > 0 && allFiles().none { it.deviceId == deviceId && (it.enrollmentId != enrollmentId || !it.exportEligible) }
    fun latestOwned(enrollmentId: Long, relativePath: String): CaptureFileRef? =
        allFiles().filter { it.enrollmentId == enrollmentId && it.relativePath == relativePath }.maxByOrNull { it.version }
    fun byShaOwned(enrollmentId: Long, relativePath: String, sha256: String): CaptureFileRef? =
        allFiles().firstOrNull { it.enrollmentId == enrollmentId && it.relativePath == relativePath && it.sha256 == sha256 }
    fun nextGlobalVersion(relativePath: String): Int =
        (allFiles().filter { it.relativePath == relativePath }.maxOfOrNull { it.version } ?: 0) + 1
    fun wasManifestImported(manifestSha256: String): Boolean

    fun markManifestImported(manifestSha256: String)

    fun latestVersion(relativePath: String): CaptureFileRef?

    fun findByPathAndSha256(relativePath: String, sha256: String): CaptureFileRef?

    fun recordFile(ref: CaptureFileRef, firstSeenUtcMs: Long)

    fun allFiles(): List<CaptureFileRef>
}
