package com.lab.ringcollect.source.ouracapture.saf

/**
 * D6：多个 ZIP 按导出时间从旧到新，仅导入 manifest 尚未入库的项。
 */
object AutoScanImportPlanner {
    fun pendingZipsOldestFirst(
        zips: List<ZipDocument>,
        manifestSha256ForZip: (ZipDocument) -> String?,
        wasManifestImported: (String) -> Boolean,
    ): List<ZipDocument> {
        return zips
            .sortedBy { it.lastModified }
            .mapNotNull { doc ->
                val sha = manifestSha256ForZip(doc) ?: return@mapNotNull null
                if (wasManifestImported(sha)) null else doc
            }
    }
}
