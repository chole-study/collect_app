package com.lab.ringcollect.core.model.session

/**
 * 采集会话（PRD v1 §3.1，D13）。睡眠 / 运动共用一套状态机；女性模块不开会话。
 * 所有绝对时间为 UTC 毫秒，时区偏移单独记（分钟）。
 */
enum class SessionKind { SLEEP, EXERCISE, OTHER }

/** 起点/终点各自的来源。 */
enum class SessionSource {
    /** 被试当场点按钮。 */
    USER,

    /** App 没有这条记录（被杀/重装/换手机），由戒指历史里的会话标记重建。 */
    RING_MARK,

    /** 事后手填时间。 */
    BACKFILL,

    /** App 自动结束（超时），不是任何人的主动操作。 */
    APP,
}

enum class SessionStatus {
    ACTIVE,

    /** 被试点了结束。 */
    ENDED,

    /** 超时自动结束（睡眠 14 小时，运动按目录/默认）。 */
    ENDED_TIMEOUT,

    /** 被试事后指定结束时间（或"不记得"，结束时间为空）。 */
    ENDED_ASSUMED,

    /** 被试丢弃：数据保留，导出时标记。 */
    DISCARDED,
}

enum class SessionEndReason { USER, TIMEOUT_RING, TIMEOUT_APP, LOW_BATTERY, CHARGING, BACKFILL }

/** 戒指会话标记的状态（起点、终点各一个）。 */
enum class RingMarkState {
    /** 没发（戒指固件不支持 / 补录 / 丢弃）。只有 App 侧时间。 */
    NOT_SENT,

    /** 已创建、等待戒指应答（未连接时由后台重试补发）。 */
    PENDING,

    /** 戒指应答成功。 */
    ACKED,

    /** 同步历史后读到了对应的 0x61 标记。 */
    CONFIRMED,

    FAILED,
}

enum class RingProfile { NIGHT_V1, EXERCISE_V1, NONE }

/** `flags` 的取值（PRD §4.7 / §5.8）。导出时按字符串写。 */
object SessionFlags {
    const val RING_MODE_LATE_START = "ring_mode_late_start"
    const val RING_MODE_MISSING = "ring_mode_missing"
    const val RING_MARK_UNSUPPORTED = "ring_mark_unsupported"

    /** 起点是事后补标记写进戒指历史的（补录，或开始时戒指没连上）。 */
    const val RING_MARK_BACKFILLED = "ring_mark_backfilled"
    const val END_ESTIMATED = "end_estimated"
    const val STREAM_GAP = "stream_gap"
    const val BATTERY_LOW_START = "battery_low_start"
    const val TZ_CHANGED = "tz_changed"
    const val SHORT_DURATION = "short_duration"
}

/**
 * 一段有类型、起止时间和来源的采集记录。
 *
 * @property sessionUuid 导出用的稳定标识。
 * @property ringSessionId 发给戒指的 u32，安全随机非零u32，持久化碰撞检查。
 * @property activityTypeId 运动类型目录 id；睡眠为 null。
 * @property catalogVersion 与 [activityTypeId] 同时出现。
 * @property nightLocalDate 睡眠：起床日（终点本地日期，用终点时区）；结束后才有。
 * @property rpe Borg CR10 0–10；运动结束后填。
 * @property flags 见 [SessionFlags]。
 */
data class CollectionSession(
    val id: Long = 0,
    val sessionUuid: String,
    val ringSessionId: Long,
    val kind: SessionKind,
    val activityTypeId: Int? = null,
    val catalogVersion: Int? = null,
    val startUtcMs: Long,
    val endUtcMs: Long? = null,
    val startTzOffsetMin: Int,
    val endTzOffsetMin: Int? = null,
    val nightLocalDate: String? = null,
    val sourceStart: SessionSource = SessionSource.USER,
    val sourceEnd: SessionSource? = null,
    val status: SessionStatus = SessionStatus.ACTIVE,
    val endReason: SessionEndReason? = null,
    val ringProfile: RingProfile = RingProfile.NONE,
    val ringMarkStartState: RingMarkState = RingMarkState.NOT_SENT,
    val ringMarkEndState: RingMarkState = RingMarkState.NOT_SENT,
    val ringMarkStartRingTsS: Long? = null,
    val ringMarkEndRingTsS: Long? = null,
    val ringMarkStartSeq: Long? = null,
    val ringMarkEndSeq: Long? = null,
    val maxDurationMin: Int,
    val batteryStartPct: Int? = null,
    val batteryEndPct: Int? = null,
    val rpeScale: String? = null,
    val rpe: Int? = null,
    val flags: Set<String> = emptySet(),
    /** 戒指标记补发已重试次数；超过上限置 FAILED。 */
    val markRetryCount: Int = 0,
    val note: String? = null,
    val createdUtcMs: Long,
    val updatedUtcMs: Long,
    val deleted: Boolean = false,
    val enrollmentId: Long = 0,
) {
    val isActive: Boolean get() = status == SessionStatus.ACTIVE

    /** 时长（毫秒）；进行中或结束时间为空返回 null。 */
    val durationMs: Long? get() = endUtcMs?.let { it - startUtcMs }

    fun withFlag(flag: String): CollectionSession = copy(flags = flags + flag)
}

/** `ring_session_mark` 表对应的模型：同步历史后由解码器写入，用来把标记状态推到 [RingMarkState.CONFIRMED]。 */
data class RingSessionMarkRecord(
    val deviceId: Long,
    val recordSeq: Long,
    val ringTsS: Long,
    val markKind: RingMarkKind,
    val sessionKind: SessionKind,
    val ringSessionId: Long,
    val activityTypeId: Int?,
    val userTsS: Long?,
    val endReason: Int?,
    val flags: Int,
    val enrollmentId: Long = 0,
)

enum class RingMarkKind { START, END, BACKFILL_START, BACKFILL_END }

/** 新建会话时的参数。 */
data class NewSession(
    val kind: SessionKind,
    val activityTypeId: Int? = null,
    val catalogVersion: Int? = null,
    val startUtcMs: Long,
    val startTzOffsetMin: Int,
    val sourceStart: SessionSource = SessionSource.USER,
    val ringProfile: RingProfile = RingProfile.NONE,
    val maxDurationMin: Int,
    val batteryStartPct: Int? = null,
    val flags: Set<String> = emptySet(),
    val enrollmentId: Long = 0,
)
