package com.lab.ringcollect.feature.sleep

import com.lab.ringcollect.core.session.BackfillResult
import com.lab.ringcollect.core.session.FinishResult
import com.lab.ringcollect.core.session.StartResult
import kotlinx.coroutines.flow.Flow

/** 睡眠模块的仓库接口：开始/起床/补录/日记。会话时间与戒指标记全部走 `SessionCoordinator`。 */
interface SleepRepository {
    fun observe(): Flow<SleepSnapshot>

    suspend fun startSleep(batteryPct: Int? = null): StartResult

    /** "我起床了"：结束时间 = 现在。 */
    suspend fun wake(sessionId: Long): FinishResult

    /** 忘了点：被试指定的结束时间（结束来源记 BACKFILL，打 end_estimated）。 */
    suspend fun endAt(sessionId: Long, endUtcMs: Long): FinishResult

    /** 不记得几点醒的：结束时间留空。 */
    suspend fun endUnknown(sessionId: Long): FinishResult

    /** 整晚事后补录。 */
    suspend fun backfill(bedUtcMs: Long, wakeUtcMs: Long): BackfillResult

    /** 保存或更新晨起日记（同一会话只有一条）。 */
    suspend fun saveDiary(sessionId: Long, diary: SleepDiary)
}
