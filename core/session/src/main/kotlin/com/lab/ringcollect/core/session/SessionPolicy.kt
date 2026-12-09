package com.lab.ringcollect.core.session

import com.lab.ringcollect.core.model.session.ActivityType
import com.lab.ringcollect.core.model.session.CollectionSession
import com.lab.ringcollect.core.model.session.SessionKind
import java.time.Instant
import java.time.ZoneOffset

/** 会话相关的纯规则（无状态、可直接单测）。 */
object SessionPolicy {
    /** 睡眠会话上限：14 小时（PRD §10 FW-S1：840 分钟），到点自动结束。 */
    const val SLEEP_MAX_MIN = 14 * 60

    /** 睡眠超过这个时长还没点"起床"，提示"忘了点起床？"。 */
    const val SLEEP_FORGOT_PROMPT_MIN = 12 * 60

    /** 戒指标记补发被拒绝（Rejected）的最多重试次数。 */
    const val MARK_MAX_RETRY = 20

    /** 补录区间的合理上限（睡眠 18 小时、运动 6 小时）。 */
    const val BACKFILL_MAX_SLEEP_MIN = 18 * 60
    const val BACKFILL_MAX_EXERCISE_MIN = 6 * 60

    /** 开始时间不早于"现在 + 此值"，允许手机/戒指时钟的少量漂移。 */
    const val FUTURE_TOLERANCE_MS = 60_000L

    fun maxDurationMin(kind: SessionKind, activity: ActivityType?): Int = when (kind) {
        SessionKind.SLEEP -> SLEEP_MAX_MIN
        SessionKind.EXERCISE -> activity?.maxDurationMin ?: ActivityType.DEFAULT_EXERCISE_MAX_MIN
        SessionKind.OTHER -> ActivityType.DEFAULT_EXERCISE_MAX_MIN
    }

    /** 到点（`start + maxDuration`）的 UTC 毫秒。 */
    fun timeoutAtUtcMs(session: CollectionSession): Long = session.startUtcMs + session.maxDurationMin * 60_000L

    fun isTimedOut(session: CollectionSession, nowUtcMs: Long): Boolean =
        session.isActive && nowUtcMs >= timeoutAtUtcMs(session)

    /** 进行中的会话是否像"忘了点结束"：睡眠超过 12 小时；运动超过其上限的一半仍未结束不提示，等超时自动结束。 */
    fun looksForgotten(session: CollectionSession, nowUtcMs: Long): Boolean {
        if (!session.isActive) return false
        val elapsedMin = (nowUtcMs - session.startUtcMs) / 60_000L
        return session.kind == SessionKind.SLEEP && elapsedMin >= SLEEP_FORGOT_PROMPT_MIN
    }

    /** 睡眠"这一晚"的归属日：起床日（终点时刻在终点时区的本地日期），格式 `yyyy-MM-dd`。 */
    fun nightLocalDate(endUtcMs: Long, endTzOffsetMin: Int): String =
        Instant.ofEpochMilli(endUtcMs).atOffset(ZoneOffset.ofTotalSeconds(endTzOffsetMin * 60)).toLocalDate().toString()

    /** 某 UTC 时刻在给定偏移下的本地日期。 */
    fun localDate(utcMs: Long, tzOffsetMin: Int): String = nightLocalDate(utcMs, tzOffsetMin)
}
