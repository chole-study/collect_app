package com.lab.ringcollect.source.ouracapture.verify

import com.lab.ringcollect.core.model.SyncError
import com.lab.ringcollect.source.ouracapture.verify.CaptureArchiveRules.appendablePaths
import com.lab.ringcollect.source.ouracapture.verify.CaptureArchiveRules.exportCompletedPath
import com.lab.ringcollect.source.ouracapture.verify.CaptureArchiveRules.isDataPath
import com.lab.ringcollect.source.ouracapture.verify.CaptureArchiveRules.manifestPath
import com.lab.ringcollect.source.ouracapture.verify.CaptureArchiveRules.metadataFiles
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.InputStream
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream

/**
 * 纯 Kotlin：校验采集助手 ZIP（契约 §10.2），对照套件 `import_phone_zip`。
 */
class CaptureArchiveVerifier {
    private val json = Json { ignoreUnknownKeys = true }

    sealed interface Result {
        data class Success(
            val manifestSha256: String,
            val dataFiles: List<VerifiedFile>,
            val totalBytes: Long,
        ) : Result

        data class Failure(
            val error: SyncError,
            val detail: String,
            /** 结构化原因（D10 #4），写进研究员日志与 sync_session.reason_code。 */
            val reasonCode: String = "UNKNOWN",
        ) : Result
    }

    data class VerifiedFile(
        val relativePath: String,
        val bytes: Long,
        val sha256: String,
        val content: ByteArray,
    ) {
        override fun equals(other: Any?) = other is VerifiedFile &&
            relativePath == other.relativePath &&
            bytes == other.bytes &&
            sha256 == other.sha256 &&
            content.contentEquals(other.content)

        override fun hashCode(): Int {
            var result = relativePath.hashCode()
            result = 31 * result + bytes.hashCode()
            result = 31 * result + sha256.hashCode()
            result = 31 * result + content.contentHashCode()
            return result
        }
    }

    /**
     * 仅读取 `manifest.tsv` 并返回其 SHA-256，供自动扫描判断 ZIP 是否已导入（不执行完整校验）。
     */
    fun peekManifestSha256(stream: InputStream): String? {
        ZipInputStream(stream).use { zip ->
            var entry: ZipEntry? = zip.nextEntry
            while (entry != null) {
                if (entry.name == manifestPath) {
                    return sha256Hex(zip.readBytes())
                }
                zip.closeEntry()
                entry = zip.nextEntry
            }
        }
        return null
    }

    fun verify(stream: InputStream): Result {
        ZipInputStream(stream).use { zip ->
            val names = mutableListOf<String>()
            val entries = linkedMapOf<String, ByteArray>()
            var entry: ZipEntry? = zip.nextEntry
            while (entry != null) {
                val name = entry.name
                if (name.contains('\\') || name.startsWith("/") || name.contains("..")) {
                    return fail(SyncError.OURA_CAPTURE_INVALID_ARCHIVE, "PATH_ESCAPE", "ZIP 路径越界: $name")
                }
                if (names.contains(name)) {
                    return fail(SyncError.OURA_CAPTURE_INVALID_ARCHIVE, "DUPLICATE_ENTRY", "重复 ZIP 项: $name")
                }
                names.add(name)
                val bytes = zip.readBytes()
                entries[name] = bytes
                zip.closeEntry()
                entry = zip.nextEntry
            }

            if (!metadataFiles.all { it in entries.keys }) {
                return fail(
                    SyncError.OURA_CAPTURE_ZIP_INCOMPLETE,
                    "MISSING_METADATA", "缺少导出元数据文件",
                )
            }

            if (names.lastOrNull() != exportCompletedPath) {
                return fail(
                    SyncError.OURA_CAPTURE_ZIP_INCOMPLETE,
                    "COMPLETED_NOT_LAST", "export_completed.json 必须是 ZIP 最后一项",
                )
            }

            val dataNames = mutableSetOf<String>()
            for (name in names) {
                if (name in metadataFiles) continue
                if (!isDataPath(name)) {
                    return fail(SyncError.OURA_CAPTURE_INVALID_ARCHIVE, "UNKNOWN_ENTRY_DIR", "非采集目录 ZIP 项: $name")
                }
                dataNames.add(name)
            }

            val manifestBytes = entries[manifestPath]
                ?: return fail(SyncError.OURA_CAPTURE_ZIP_INCOMPLETE, "MANIFEST_MISSING", "缺少 manifest.tsv")
            val manifestSha256 = sha256Hex(manifestBytes)
            val manifestRows = parseManifest(manifestBytes)
                ?: return fail(SyncError.OURA_CAPTURE_INVALID_ARCHIVE, "MANIFEST_FORMAT", "manifest.tsv 格式错误")

            val manifestPaths = manifestRows.map { it.path }
            if (manifestPaths.size != manifestPaths.toSet().size) {
                return fail(SyncError.OURA_CAPTURE_INVALID_ARCHIVE, "MANIFEST_DUPLICATE_PATH", "manifest 含重复路径")
            }
            if (dataNames != manifestPaths.toSet()) {
                return fail(
                    SyncError.OURA_CAPTURE_INVALID_ARCHIVE,
                    "MANIFEST_MISMATCH", "清单与 ZIP 数据文件列表不一致",
                )
            }

            val completedBytes = entries[exportCompletedPath]
                ?: return fail(SyncError.OURA_CAPTURE_ZIP_INCOMPLETE, "COMPLETED_MISSING", "缺少 export_completed.json")
            val completed = runCatching {
                json.decodeFromString<ExportCompleted>(completedBytes.decodeToString())
            }.getOrElse {
                return fail(SyncError.OURA_CAPTURE_ZIP_INCOMPLETE, "COMPLETED_UNPARSEABLE", "export_completed.json 无法解析")
            }
            if (!completed.complete) {
                return fail(SyncError.OURA_CAPTURE_ZIP_INCOMPLETE, "EXPORT_NOT_COMPLETE", "导出未完成 (complete!=true)")
            }
            if (completed.files != manifestRows.size) {
                return fail(
                    SyncError.OURA_CAPTURE_ZIP_INCOMPLETE,
                    "FILE_COUNT_MISMATCH", "files 与 manifest 行数不一致",
                )
            }

            val verified = mutableListOf<VerifiedFile>()
            var total = 0L
            for (row in manifestRows) {
                val content = entries[row.path]
                    ?: return fail(SyncError.OURA_CAPTURE_ZIP_INCOMPLETE, "LISTED_FILE_MISSING", "缺少登记文件: ${row.path}")
                val actualBytes = content.size.toLong()
                val actualSha = sha256Hex(content)
                if (actualBytes != row.bytes) {
                    return fail(
                        SyncError.OURA_CAPTURE_INVALID_ARCHIVE,
                        "SIZE_MISMATCH", "文件大小错误: ${row.path}",
                    )
                }
                if (!actualSha.equals(row.sha256, ignoreCase = true)) {
                    return fail(
                        SyncError.OURA_CAPTURE_INVALID_ARCHIVE,
                        "HASH_MISMATCH", "文件哈希错误: ${row.path}",
                    )
                }
                verified.add(VerifiedFile(row.path, row.bytes, actualSha.lowercase(), content))
                total += row.bytes
            }

            return Result.Success(
                manifestSha256 = manifestSha256,
                dataFiles = verified.sortedBy { it.relativePath },
                totalBytes = total,
            )
        }
    }

    private fun fail(error: SyncError, reasonCode: String, detail: String): Result.Failure =
        Result.Failure(error, detail, reasonCode)

    private data class ManifestRow(val path: String, val bytes: Long, val sha256: String)

    private fun parseManifest(bytes: ByteArray): List<ManifestRow>? {
        val lines = bytes.decodeToString().lines().filter { it.isNotBlank() }
        if (lines.isEmpty() || !lines[0].startsWith("path")) return null
        val rows = mutableListOf<ManifestRow>()
        for (line in lines.drop(1)) {
            val parts = line.split('\t')
            if (parts.size < 3) return null
            val bytes = parts[1].toLongOrNull() ?: return null
            rows.add(ManifestRow(parts[0], bytes, parts[2].lowercase()))
        }
        return rows
    }

    @Serializable
    private data class ExportCompleted(
        val complete: Boolean = false,
        val files: Int = 0,
    )

    companion object {
        fun sha256Hex(bytes: ByteArray): String {
            val digest = MessageDigest.getInstance("SHA-256")
            return digest.digest(bytes).joinToString("") { "%02x".format(it) }
        }

        fun isAppendablePath(path: String): Boolean = path in appendablePaths
    }
}
