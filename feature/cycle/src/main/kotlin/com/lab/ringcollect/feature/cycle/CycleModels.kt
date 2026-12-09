package com.lab.ringcollect.feature.cycle

/** 经血量（PRD §6.1）。`SPOTTING` = 点滴出血。 */
enum class PeriodFlow { SPOTTING, LIGHT, MEDIUM, HEAVY }

/** 排卵试纸自己读的结果（PRD §6.4）：阴性 / 阳性 / 峰值 / 无效。 */
enum class LhRead { NEG, POS, PEAK, INVALID }

/** 一段经期；`endLocalDate == null` 表示还没结束。 */
data class PeriodRecord(
    val labelId: Long,
    val startLocalDate: String,
    val endLocalDate: String?,
    val flow: PeriodFlow,
) {
    val isOpen: Boolean get() = endLocalDate == null
}

data class DailyFlowRecord(val labelId: Long, val localDate: String, val isPeriod: Boolean, val flow: PeriodFlow?)

/**
 * 一次试纸检测。照片本身不会在界面上再出现（只保留附件 id 与哈希）。
 * @property attachmentId 照片附件 id；`noPhoto` 时为 null。
 */
data class LhTestRecord(
    val labelId: Long,
    val testUtcMs: Long,
    val localDate: String,
    val read: LhRead,
    val attachmentId: Long?,
    val noPhoto: Boolean,
    val qualityFlag: String?,
    val note: String?,
)

data class NotTestedRecord(val labelId: Long, val localDate: String, val reason: String?)

data class CycleSnapshot(
    val periods: List<PeriodRecord> = emptyList(),
    val dailyFlow: List<DailyFlowRecord> = emptyList(),
    val lhTests: List<LhTestRecord> = emptyList(),
    val notTested: List<NotTestedRecord> = emptyList(),
) {
    val openPeriod: PeriodRecord? get() = periods.firstOrNull { it.isOpen }
}

/** 已经去掉 EXIF、缩放到长边 ≤ 1600 px、JPEG ≤ 500 KB 的照片，可直接作为附件保存。 */
class SanitizedPhoto(val jpeg: ByteArray, val width: Int, val height: Int)

object PhotoLimits {
    const val MAX_EDGE_PX = 1600
    const val MAX_BYTES = 500 * 1024
    const val MAX_RETAKES = 3
}
