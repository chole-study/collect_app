package com.lab.ringcollect.feature.cycle

import kotlinx.coroutines.flow.Flow

/** 女性模块仓库：全部是"记录动作"，不做任何预测或分析。 */
interface CycleRepository {
    suspend fun currentEnrollmentId(): Long = error("Enrollment unavailable")
    /** 经期与流量保留全部日期，试纸记录查询最近 [days] 天。 */
    fun observe(days: Int = 120): Flow<CycleSnapshot>

    /** 保存本地日期区间。结束日期为空时开启经期；返回 null 表示与已有记录重叠。 */
    suspend fun startPeriod(localDate: String, flow: PeriodFlow, endLocalDate: String? = null): Long?

    suspend fun endPeriod(labelId: Long, endLocalDate: String): Boolean

    /** 逐日记录（可选）：当天是不是经期、经血量；同一天只有一条，重复写入覆盖。 */
    suspend fun setDailyFlow(localDate: String, isPeriod: Boolean, flow: PeriodFlow?): Long

    /**
     * 记录一次排卵试纸检测。[photo] 为空表示没拍照（`no_photo`）。
     * 先保存标签得到 id，再把照片挂在这个标签上；照片保存失败时标签仍保留并标 `no_photo`。
     */
    suspend fun recordLhTest(
        read: LhRead,
        testUtcMs: Long,
        photo: SanitizedPhoto?,
        qualityFlag: String? = null,
        note: String? = null,
        expectedEnrollmentId: Long? = null,
    ): LhTestRecord

    suspend fun deleteLhTest(labelId: Long)

    /** 当天没做检测：说一声，数据里就能区分"没测"和"没记"。 */
    suspend fun markNotTested(localDate: String, reason: String?): Long

    /** 一段时间没戴戒指（充电、忘了、不舒服…）。 */
    suspend fun markNotWorn(fromUtcMs: Long, toUtcMs: Long, reason: String, ring: String = "BOTH"): Long
}
