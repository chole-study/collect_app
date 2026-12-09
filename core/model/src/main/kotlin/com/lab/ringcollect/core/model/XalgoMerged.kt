package com.lab.ringcollect.core.model

/**
 * XALGO 5 列合并标准一行（契约 §8.1）。
 * 时间格式 `dd/MM/yyyy HH:mm:ss`（本地时区）仅在导出 CSV 中使用，不在此类中强制格式。
 */
data class XalgoMergedRow(
    val tsUtcMs: Long,
    val skinTempC: Double?,
    val heatFluxUv: Double?,
    val heartRate: Double?,
    /** 0=皮温/热流行；1=心率行。 */
    val code: Int,
)

/** 契约 §8.1 表头，供导出与校验脚本共用。 */
object XalgoMergedCsvFormat {
    const val HEADER = "Datetime,skintemp_C,heatflux_uV,heart_rate,code"
}
