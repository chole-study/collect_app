package com.lab.ringcollect.feature.exercise

import com.lab.ringcollect.core.model.session.ActivityType
import com.lab.ringcollect.core.model.session.CollectionSession

/** 运动页的仓库层快照（只含采集状态，不含任何分析结果）。 */
data class ExerciseSnapshot(
    val active: CollectionSession? = null,
    /** 最近一次已结束的运动（RPE 挂在它上面）。 */
    val lastEnded: CollectionSession? = null,
    val recent: List<CollectionSession> = emptyList(),
)

/** 运动类型选择器的展示项。`recommended` 只给补录里的核心类型用。 */
data class ActivityChoice(val type: ActivityType, val recommended: Boolean)

object RpeScale {
    const val CR10 = "CR10"
    val RANGE = 0..10

    /** Borg CR10 的中文锚点（只给界面做辅助文字）。 */
    fun anchorZh(rpe: Int): String = when (rpe) {
        0 -> "完全不累"
        1 -> "非常轻松"
        2 -> "轻松"
        3 -> "适中"
        4 -> "稍微吃力"
        5 -> "吃力"
        6 -> "吃力偏重"
        7 -> "很吃力"
        8 -> "非常吃力"
        9 -> "接近极限"
        else -> "极限"
    }
}
