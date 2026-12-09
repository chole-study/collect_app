package com.lab.ringcollect.core.model.repo

import com.lab.ringcollect.core.model.RingType

/**
 * 睡眠分期可用性（契约 D2：无分期须显式说明缺失及原因，不隐藏）。
 */
data class SleepStageAvailability(
    val ringType: RingType,
    /** 夜晚归属本地日期（起床日）"yyyy-MM-dd"。 */
    val localDate: String,
    val available: Boolean,
    val sampleCount: Int = 0,
    val missingReason: String? = null,
)

/** 夜间心率摘要（睡眠 Tab 叠加曲线用）。 */
data class NightHeartRateSummary(
    val deviceId: Long,
    val ringType: RingType,
    val localDate: String,
    val medianBpm: Double?,
    val sampleCount: Int,
    val valid: Boolean,
    val missingReason: String? = null,
)

/** Oura 步数估算标定结果。 */
data class OuraStepCalibration(
    val scaleFactor: Double,
    val mapePercent: Double?,
    val overlappingWindows: Int,
    val modelVersion: String,
)

/** Oura `source=DERIVED` 步数按日对照汇总（D6：不进入 [DailySteps.steps]）。 */
data class DailyStepsDerivedComparison(
    val deviceId: Long,
    val ringType: RingType,
    val localDate: String,
    val derivedSteps: Int,
)
