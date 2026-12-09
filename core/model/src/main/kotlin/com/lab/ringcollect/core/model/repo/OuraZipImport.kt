package com.lab.ringcollect.core.model.repo

import kotlinx.coroutines.flow.Flow

/**
 * 用户通过系统文件选择器选中的 Oura 导出 ZIP 导入进度（WP1 实现；WP6 假实现）。
 *
 * @param contentUri `content://` 字符串，界面不得记录或展示完整路径中的敏感信息。
 */
sealed interface OuraZipImportProgress {
    data class Running(val message: String, val fraction: Float? = null) : OuraZipImportProgress
    data class Succeeded(val importedUtcMs: Long) : OuraZipImportProgress
    data class Failed(val message: String) : OuraZipImportProgress
}
