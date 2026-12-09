package com.lab.ringcollect.core.sync

import com.lab.ringcollect.core.model.SyncError
import com.lab.ringcollect.core.model.SyncSummary

internal data class ImportVerdict(
    val complete: Boolean,
    val error: SyncError?,
    val noNewZip: Boolean = false,
    /** D10 #4：第一个坏包的结构化原因与文件名。 */
    val reasonCode: String? = null,
    val reasonFile: String? = null,
)

/**
 * 汇总多个 ZIP 的结果（D6 WP1 第 8 条）：
 * - 至少一个成功：会话 `complete=true`；有坏包时把第一个坏包的错误作为警告写进 `sync_session.error`。
 * - 全部是坏包：`complete=false`，错误取第一个。
 * - 流本身失败（取消选择、没有新文件、…）：`complete=false`，用该错误；"没有新文件"单独标记。
 */
internal fun judgeImport(completions: List<SyncSummary>, fatal: SyncError?): ImportVerdict {
    if (fatal != null) {
        return ImportVerdict(complete = false, error = fatal, noNewZip = fatal == SyncError.OURA_CAPTURE_NO_NEW_ZIP)
    }
    if (completions.isEmpty()) return ImportVerdict(false, SyncError.OURA_CAPTURE_NO_NEW_ZIP, noNewZip = true)
    val good = completions.filter { it.complete }
    val bad = completions.filter { !it.complete }
    return when {
        good.isEmpty() -> ImportVerdict(
            false, bad.first().error ?: SyncError.OURA_CAPTURE_INVALID_ARCHIVE,
            reasonCode = bad.first().reasonCode, reasonFile = bad.first().reasonFile,
        )
        bad.isNotEmpty() -> ImportVerdict(
            true, bad.first().error ?: SyncError.OURA_CAPTURE_INVALID_ARCHIVE,
            reasonCode = bad.first().reasonCode, reasonFile = bad.first().reasonFile,
        )
        else -> ImportVerdict(true, good.firstNotNullOfOrNull { it.error })
    }
}
