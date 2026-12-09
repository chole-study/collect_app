package com.lab.ringcollect.feature.exercise

import com.lab.ringcollect.core.model.session.ActivityType
import com.lab.ringcollect.core.session.BackfillResult
import com.lab.ringcollect.core.session.FinishResult
import com.lab.ringcollect.core.session.StartResult
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

/** 运动模块的仓库接口。会话时间与戒指标记全部走 `SessionCoordinator`。 */
interface ExerciseRepository {
    fun observe(): Flow<ExerciseSnapshot>

    /** 目录 v2 的选择器项：含游泳（不可选）与未退役的自定义活动，不含 id 6。 */
    fun choices(): List<ActivityChoice>

    fun choicesFlow(): StateFlow<List<ActivityChoice>>

    suspend fun refreshChoices()

    /** 保存自定义活动。名称不合法时返回 null。 */
    suspend fun addCustom(nameZh: String): ActivityType?

    /** 从选择器删除自定义活动。已有会话保留。 */
    suspend fun deleteCustom(activityTypeId: Int): Boolean

    suspend fun start(activityTypeId: Int, batteryPct: Int? = null): StartResult

    suspend fun end(sessionId: Long): FinishResult

    suspend fun endAt(sessionId: Long, endUtcMs: Long): FinishResult

    suspend fun endUnknown(sessionId: Long): FinishResult

    suspend fun discard(sessionId: Long): FinishResult

    suspend fun backfill(activityTypeId: Int, startUtcMs: Long, endUtcMs: Long): BackfillResult

    /** 保存主观用力程度 0–10（Borg CR10）；同一次运动只有一个值，重复保存覆盖。 */
    suspend fun saveRpe(sessionId: Long, rpe: Int): Boolean
}
