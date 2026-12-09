package com.lab.ringcollect.core.model.session

/**
 * 戒指会话标记接口（PRD §10：`06 10` 开始、`06 11` 结束、`06 12` 查询、`06 14` 补标记）。
 *
 * 固件 V1.16/V1.17 的 FW-S1/S2 尚未交付：当前绑定的实现是 [supported]=false 的占位，编排层只在本地记录会话，
 * 并把标记状态保持 [RingMarkState.NOT_SENT]、打 `ring_mark_unsupported` 标记；固件到位后只需替换实现。
 */
interface RingSessionMarker {
    /** 固件是否支持会话命令。false 时 [start]/[end]/[backfill] 一律返回 [MarkResult.Unsupported]。 */
    val supported: Boolean

    /** `06 10`：开始会话并切换采集模式。幂等：同一 `ringSessionId` 重复发送返回成功且不重复写标记。 */
    suspend fun start(request: MarkStartRequest): MarkResult

    /** `06 11`：结束会话。幂等。 */
    suspend fun end(request: MarkEndRequest): MarkResult

    /** `06 14`：补写标记，只写历史，不切换采集模式。 */
    suspend fun backfill(request: MarkBackfillRequest): MarkResult

    /** `06 12`：查询戒指当前会话；未连接/不支持返回 null。 */
    suspend fun query(): RingSessionQuery?

    /** 绝对总时长扩展；默认旧固件不支持。 */
    suspend fun extend(ringSessionId: Long, newMaxDurationMin: Int): MarkResult = MarkResult.Unsupported

    /** 同步历史后读到的 0x61 标记（用于把状态推到 CONFIRMED，并重建孤立会话）。 */
    suspend fun readMarks(): List<RingSessionMarkRecord>
}

data class MarkStartRequest(
    val ringSessionId: Long,
    val kind: SessionKind,
    val profile: RingProfile,
    val activityTypeId: Int?,
    val catalogVersion: Int?,
    val maxDurationMin: Int,
    /** 被试声明的开始时间（UTC 秒）。 */
    val userStartTsS: Long,
    /** 补发：[userStartTsS] 早于当前时间（bit0 RETRO）。 */
    val retro: Boolean,
)

data class MarkEndRequest(
    val ringSessionId: Long,
    val userEndTsS: Long,
    /** 0=用户，1=App 清理。 */
    val reason: Int,
    val retro: Boolean,
)

data class MarkBackfillRequest(
    val ringSessionId: Long,
    val markKind: RingMarkKind,
    val kind: SessionKind,
    val activityTypeId: Int?,
    val userTsS: Long,
)

sealed interface MarkResult {
    /** 戒指应答成功。 */
    data class Acked(
        val ringTsS: Long,
        val markSeq: Long?,
        val batteryPct: Int?,
        val effectiveMaxMin: Int? = null,
    ) : MarkResult

    /** 没连上 / 发送失败：会话照常进行，后台重试补发。 */
    data object NotConnected : MarkResult

    /** 固件不支持（占位实现）。 */
    data object Unsupported : MarkResult

    /** 戒指拒绝：1=已有其他会话 2=低电 3=不支持的 profile 4=参数错误 5=RTC 无效。 */
    data class Rejected(val code: Int) : MarkResult
}

data class RingSessionQuery(
    val active: Boolean,
    val ringSessionId: Long?,
    val kind: SessionKind?,
    val remainingMin: Int?,
)

/** 与设备无关的时间源，便于测试（编排层不直接用 `System.currentTimeMillis`）。 */
interface TimeSource {
    fun nowUtcMs(): Long
    fun zone(): java.time.ZoneId

    /** 某 UTC 时刻在当前时区的偏移（分钟）。 */
    fun offsetMinutesAt(utcMs: Long): Int =
        zone().rules.getOffset(java.time.Instant.ofEpochMilli(utcMs)).totalSeconds / 60
}

object SystemTimeSource : TimeSource {
    override fun nowUtcMs(): Long = System.currentTimeMillis()
    override fun zone(): java.time.ZoneId = java.time.ZoneId.systemDefault()
}
