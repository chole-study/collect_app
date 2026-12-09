package com.lab.ringcollect.core.model

/**
 * Oura ZIP 导入方式（契约 §10.0、决策 D3）。
 *
 * @property AUTO_SCAN 已持久授权 `Download/OuraCapture/`，定时/解锁/同步时先扫描新 ZIP。
 * @property MANUAL_ONLY 仅提醒 + 用户手动 SAF 选 ZIP（V §D1 未通过持久授权目录时默认）。
 */
enum class OuraImportMode {
    AUTO_SCAN,
    MANUAL_ONLY,
}
