package com.lab.ringcollect.feature.sleep

import com.lab.ringcollect.core.model.session.CollectionSession

/**
 * 睡眠日记（晨起问卷，PRD §4）。全部可选——被试不想填也不影响数据。
 *
 * @property quality 主观睡眠质量 1–5。
 * @property awakenings 夜醒次数。
 * @property disturbances 干扰事件（可选）：unwell / alcohol / late_night / travel / other。
 */
data class SleepDiary(
    val quality: Int? = null,
    val awakenings: Int? = null,
    val disturbances: Set<String> = emptySet(),
    val note: String? = null,
) {
    val isEmpty: Boolean get() = quality == null && awakenings == null && disturbances.isEmpty() && note.isNullOrBlank()

    companion object {
        val DISTURBANCE_OPTIONS = listOf("unwell", "alcohol", "late_night", "travel", "other")
    }
}

/** 睡眠页需要的全部状态（仓库层产出，不含任何分析结果）。 */
data class SleepSnapshot(
    /** 正在睡的会话。 */
    val active: CollectionSession? = null,
    /** 最近一次已结束的睡眠会话（晨起日记挂在它上面）。 */
    val lastEnded: CollectionSession? = null,
    /** [lastEnded] 的日记；null = 还没填。 */
    val lastDiary: SleepDiary? = null,
    /** 最近的睡眠会话，新的在前。 */
    val recent: List<CollectionSession> = emptyList(),
)
