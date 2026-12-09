package com.lab.ringcollect.source.ouracapture.verify

/**
 * 与采集套件 `pc/launcher.py` 的 `import_phone_zip` 及契约 §10.2 对齐的路径与元数据规则。
 */
internal object CaptureArchiveRules {
    val deviceFolders = setOf(
        "codex_ble",
        "codex_parsed",
        "codex_models",
        "codex_model_values",
        "codex_http",
        "codex_cloud",
    )

    val metadataFiles = setOf(
        "manifest.tsv",
        "export_info.json",
        "README.txt",
        "export_completed.json",
    )

    const val manifestPath = "manifest.tsv"
    const val exportCompletedPath = "export_completed.json"

    val fileNameRegex = Regex("^[A-Za-z0-9_][A-Za-z0-9_.-]*$")

    /** 已知追加型路径前缀（契约 §10.3）。 */
    val appendablePaths = setOf(
        "device/codex_ble/events.tsv",
        "device/codex_ble/payloads.bin",
    )

    fun isDataPath(path: String): Boolean {
        val parts = path.split('/')
        if (parts.size != 3 || parts[0] != "device") return false
        if (parts[1] !in deviceFolders) return false
        return fileNameRegex.matches(parts[2])
    }
}
