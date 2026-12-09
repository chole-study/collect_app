package com.lab.ringcollect.source.ouracapture.verify

import com.lab.ringcollect.source.ouracapture.verify.CaptureArchiveVerifier.Companion.sha256Hex
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

internal object SyntheticCaptureZip {
    data class Spec(
        val dataFiles: Map<String, ByteArray> = mapOf(
            "device/codex_ble/events.tsv" to "direction\tlen\n".toByteArray(),
        ),
        val manifestOverride: String? = null,
        val complete: Boolean = true,
        val fileCountOverride: Int? = null,
        val omitExportCompleted: Boolean = false,
        val extraTrailingEntry: String? = null,
        val corruptShaFor: String? = null,
    )

    fun build(spec: Spec = Spec()): ByteArray {
        val manifest = spec.manifestOverride ?: buildManifest(spec.dataFiles, spec.corruptShaFor)
        val completedJson = buildExportCompleted(spec)
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zip ->
            fun put(path: String, bytes: ByteArray) {
                zip.putNextEntry(ZipEntry(path))
                zip.write(bytes)
                zip.closeEntry()
            }
            put("README.txt", "test".toByteArray())
            put("export_info.json", "{}".toByteArray())
            put("manifest.tsv", manifest.toByteArray())
            for ((path, bytes) in spec.dataFiles.entries.sortedBy { it.key }) {
                put(path, bytes)
            }
            if (!spec.omitExportCompleted) {
                put("export_completed.json", completedJson.toByteArray())
            }
            spec.extraTrailingEntry?.let { put(it, ByteArray(1)) }
        }
        return out.toByteArray()
    }

    private fun buildManifest(files: Map<String, ByteArray>, corruptShaFor: String?): String {
        val sb = StringBuilder("path\tbytes\tsha256\n")
        for ((path, bytes) in files.entries.sortedBy { it.key }) {
            var sha = sha256Hex(bytes)
            if (path == corruptShaFor) sha = "0".repeat(64)
            sb.append(path).append('\t').append(bytes.size).append('\t').append(sha).append('\n')
        }
        return sb.toString()
    }

    private fun buildExportCompleted(spec: Spec): String {
        val files = spec.fileCountOverride ?: spec.dataFiles.size
        return """{"complete":${spec.complete},"files":$files}"""
    }
}
