package com.lab.ringcollect.source.ouraextract

import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * 把采集版已经写在磁盘上的六类目录，打成和采集数据助手同一套校验规则的 ZIP。
 * 场景只写进说明，不按场景删文件。
 */
class CaptureSnapshot {
    fun build(root: File, spec: ArchiveSpec): ByteArray {
        val files = mutableListOf<Pair<String, ByteArray>>()
        for (folder in FOLDERS) {
            val children = File(root, folder).listFiles() ?: continue
            for (file in children.filter { it.isFile }.sortedBy { it.name }) {
                if (!FILE_NAME.matches(file.name)) continue
                files += "device/$folder/${file.name}" to file.readBytes()
            }
        }
        if (files.isEmpty()) throw IllegalStateException("采集目录里还没有文件")

        val manifest = buildString {
            append("path\tbytes\tsha256\n")
            for ((path, bytes) in files) {
                append(path).append('\t').append(bytes.size).append('\t').append(sha256(bytes)).append('\n')
            }
        }.encodeToByteArray()
        val info = exportInfo(spec).encodeToByteArray()
        val readme = "Oura capture mobile export\n六类采集目录的累计快照。场景标记不裁剪文件。\n".encodeToByteArray()
        val completed = """{"complete":true,"files":${files.size}}""".encodeToByteArray()

        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zip ->
            for ((path, bytes) in files) {
                zip.putNextEntry(ZipEntry(path))
                zip.write(bytes)
                zip.closeEntry()
            }
            write(zip, "manifest.tsv", manifest)
            write(zip, "export_info.json", info)
            write(zip, "README.txt", readme)
            write(zip, "export_completed.json", completed)
        }
        return out.toByteArray()
    }

    private fun exportInfo(spec: ArchiveSpec): String = buildString {
        append('{')
        field("scene", spec.scene)
        field("scene_id", spec.sceneId)
        field("scene_start_epoch_ms", spec.sceneStartEpochMs)
        field("scene_end_epoch_ms", spec.sceneEndEpochMs)
        field("scene_active_at_export", spec.sceneActive)
        field("scene_markers_are_snapshot_context", true)
        field("markers_are_filter", false)
        field("exporter_version", OuraExportContract.EXPORTER_VERSION)
        field("timezone", spec.timezone)
        field("workflow", spec.workflow.wire)
        field("require_fresh_sync", false)
        field("sync_request_id", spec.requestId)
        field("sync_boundary_epoch_ms", spec.boundaryEpochMs)
        field("schema_version", 1)
        field("scope", "cumulative_six_capture_folders")
        field("snapshot_requested_epoch_ms", spec.snapshotEpochMs)
        field("full_https_bodies_included", false)
        append("\"source\":\"installed_capture_folders\"}")
    }

    private fun StringBuilder.field(name: String, value: String) {
        append('"').append(name).append("\":\"").append(escape(value)).append("\",")
    }

    private fun StringBuilder.field(name: String, value: Long) {
        append('"').append(name).append("\":").append(value).append(',')
    }

    private fun StringBuilder.field(name: String, value: Int) {
        append('"').append(name).append("\":").append(value).append(',')
    }

    private fun StringBuilder.field(name: String, value: Boolean) {
        append('"').append(name).append("\":").append(value).append(',')
    }

    private fun escape(value: String): String = value
        .replace("\\", "\\\\")
        .replace("\"", "\\\"")

    private fun write(zip: ZipOutputStream, name: String, bytes: ByteArray) {
        zip.putNextEntry(ZipEntry(name))
        zip.write(bytes)
        zip.closeEntry()
    }

    private fun sha256(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        return digest.joinToString("") { "%02x".format(it) }
    }

    companion object {
        val FOLDERS = listOf(
            "codex_ble",
            "codex_parsed",
            "codex_models",
            "codex_model_values",
            "codex_http",
            "codex_cloud",
        )
        private val FILE_NAME = Regex("^[A-Za-z0-9_][A-Za-z0-9_.-]*$")
    }
}
