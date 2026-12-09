package com.lab.ringcollect.source.ouracapture.store

import com.lab.ringcollect.core.model.CaptureFileRef

/** 单测用内存索引。 */
class InMemoryCaptureFileIndex : CaptureFileIndex {
    private val ownedManifests = mutableSetOf<Pair<Long, String>>()
    override fun wasManifestImportedOwned(enrollmentId: Long, manifestSha256: String) = (enrollmentId to manifestSha256) in ownedManifests
    override fun markManifestImportedOwned(enrollmentId: Long, manifestSha256: String) { ownedManifests.add(enrollmentId to manifestSha256) }
    private val importedManifests = mutableSetOf<String>()
    private val files = mutableListOf<CaptureFileRef>()

    override fun wasManifestImported(manifestSha256: String): Boolean =
        manifestSha256 in importedManifests

    override fun markManifestImported(manifestSha256: String) {
        importedManifests.add(manifestSha256)
    }

    override fun latestVersion(relativePath: String): CaptureFileRef? =
        files.filter { it.relativePath == relativePath }.maxByOrNull { it.version }

    override fun findByPathAndSha256(relativePath: String, sha256: String): CaptureFileRef? =
        files.find { it.relativePath == relativePath && it.sha256 == sha256 }

    override fun recordFile(ref: CaptureFileRef, firstSeenUtcMs: Long) {
        files.add(ref)
    }

    override fun allFiles(): List<CaptureFileRef> = files.toList()
}
