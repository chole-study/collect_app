package com.lab.ringcollect.feature.export

import java.io.File

/** 导出包里日志的再脱敏：研究员日志写入时已脱敏，这里是第二道保险。 */
object LogRedactor {
    private val longHex = Regex("[0-9A-Fa-f]{32,}")
    private val secretKv = Regex("(?i)(upload_token|research_key|auth_id|authid|token|secret|password)(\\s*[=:]\\s*)(\\S+)")
    private val bearer = Regex("(?i)(bearer\\s+)(\\S+)")

    fun redact(text: String): String =
        bearer.replace(
            secretKv.replace(longHex.replace(text, "***")) { "${it.groupValues[1]}${it.groupValues[2]}***" },
        ) { "${it.groupValues[1]}***" }
}

/** 调用方持有 ExportFileGate；只回收旧明文临时副本，旧密文保留供研究人员处理。 */
object ExportTempCleaner {
    fun clean(filesDir: File): Int {
        val root = filesDir.canonicalFile
        val leftovers = filesDir.listFiles { f -> f.isFile && f.name.startsWith("export_tmp_") }.orEmpty()
        return leftovers.count { file ->
            try {
                file.canonicalFile.parentFile == root &&
                    !file.inputStream().use(::hasRceMagic) && file.delete() && !file.exists()
            } catch (_: Exception) { false }
        }
    }
}
