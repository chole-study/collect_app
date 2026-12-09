package com.lab.ringcollect.source.ouracapture.store

import android.content.Context
import com.lab.ringcollect.core.model.CaptureFileRef
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

/** WP1 默认实现：JSON 持久化在 `filesDir/oura_capture/index.json`。 */
@Singleton
class JsonCaptureFileIndex @Inject constructor(
    @ApplicationContext context: Context,
) : CaptureFileIndex {
    override fun wasManifestImportedOwned(enrollmentId: Long, manifestSha256: String) = wasManifestImported("$enrollmentId:$manifestSha256")
    override fun markManifestImportedOwned(enrollmentId: Long, manifestSha256: String) = markManifestImported("$enrollmentId:$manifestSha256")
    private val json = Json { ignoreUnknownKeys = true; prettyPrint = false }
    private val rootDir = File(context.filesDir, "oura_capture")
    private val indexFile = File(rootDir, "index.json")

    @Synchronized
    private fun loadIndex(): IndexPayload {
        if (!indexFile.isFile) return IndexPayload()
        val loaded = runCatching { json.decodeFromString<IndexPayload>(indexFile.readText()) }
            .getOrElse { IndexPayload() }
        return IndexPayload(
            importedManifestSha256 = loaded.importedManifestSha256.toMutableList(),
            files = loaded.files.toMutableList(),
        )
    }

    @Synchronized
    private fun persist(payload: IndexPayload) {
        rootDir.mkdirs()
        indexFile.writeText(json.encodeToString(payload))
    }

    override fun wasManifestImported(manifestSha256: String): Boolean =
        loadIndex().importedManifestSha256.contains(manifestSha256)

    override fun markManifestImported(manifestSha256: String) {
        val payload = loadIndex()
        if (!payload.importedManifestSha256.contains(manifestSha256)) {
            payload.importedManifestSha256.add(manifestSha256)
            persist(payload)
        }
    }

    override fun latestVersion(relativePath: String): CaptureFileRef? =
        loadIndex().files.map { it.toRef() }
            .filter { it.relativePath == relativePath }
            .maxByOrNull { it.version }

    override fun findByPathAndSha256(relativePath: String, sha256: String): CaptureFileRef? =
        loadIndex().files.map { it.toRef() }
            .find { it.relativePath == relativePath && it.sha256 == sha256 }

    override fun recordFile(ref: CaptureFileRef, firstSeenUtcMs: Long) {
        val payload = loadIndex()
        payload.files.add(StoredRow(ref, firstSeenUtcMs))
        persist(payload)
    }

    override fun allFiles(): List<CaptureFileRef> =
        loadIndex().files.map { it.toRef() }

    @Serializable
    private data class IndexPayload(
        val importedManifestSha256: MutableList<String> = mutableListOf(),
        val files: MutableList<StoredRow> = mutableListOf(),
    )

    @Serializable
    private data class StoredRow(
        val deviceId: Long,
        val relativePath: String,
        val version: Int,
        val localPath: String,
        val bytes: Long,
        val sha256: String,
        val appendOfVersion: Int? = null,
        val firstSeenUtcMs: Long,
        val enrollmentId: Long = 0,
        val exportEligible: Boolean = false,
    ) {
        constructor(ref: CaptureFileRef, firstSeenUtcMs: Long) : this(
            deviceId = ref.deviceId,
            relativePath = ref.relativePath,
            version = ref.version,
            localPath = ref.localPath,
            bytes = ref.bytes,
            sha256 = ref.sha256,
            appendOfVersion = ref.appendOfVersion,
            firstSeenUtcMs = firstSeenUtcMs,
            enrollmentId = ref.enrollmentId,
            exportEligible = ref.exportEligible,
        )

        fun toRef(): CaptureFileRef = CaptureFileRef(
            enrollmentId = enrollmentId,
            exportEligible = exportEligible,
            deviceId = deviceId,
            relativePath = relativePath,
            version = version,
            localPath = localPath,
            bytes = bytes,
            sha256 = sha256,
            appendOfVersion = appendOfVersion,
        )
    }
}
