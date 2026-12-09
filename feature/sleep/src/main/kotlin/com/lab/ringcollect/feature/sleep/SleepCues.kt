package com.lab.ringcollect.feature.sleep

import com.lab.ringcollect.core.model.session.CollectionSession
import com.lab.ringcollect.core.model.session.RingMarkState
import com.lab.ringcollect.core.model.session.SessionFlags
import com.lab.ringcollect.core.model.session.SessionKind
import com.lab.ringcollect.core.model.session.SessionStatus
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/** 就寝前的电量提示。取不到电量时不提示。 */
enum class BatteryPrompt { LOW, VERY_LOW }

fun batteryPrompt(percent: Int?): BatteryPrompt? = when {
    percent == null -> null
    percent < 15 -> BatteryPrompt.VERY_LOW
    percent < 25 -> BatteryPrompt.LOW
    else -> null
}

/** 仅当戒指支持会话标记时才有一行字。不支持时返回 null，界面什么都不显示。 */
enum class SleepRingMarkLine { RECORDED, WAITING }

fun sleepRingMarkLine(session: CollectionSession?): SleepRingMarkLine? {
    if (session == null || session.kind != SessionKind.SLEEP) return null
    if (SessionFlags.RING_MARK_UNSUPPORTED in session.flags) return null
    return when (session.ringMarkStartState) {
        RingMarkState.ACKED, RingMarkState.CONFIRMED -> SleepRingMarkLine.RECORDED
        RingMarkState.PENDING, RingMarkState.NOT_SENT -> SleepRingMarkLine.WAITING
        RingMarkState.FAILED -> null
    }
}

/**
 * 定时提醒发不发。已有当晚睡眠会话、或当天试纸已记录，就不再发。
 * 纯函数，方便单测；WorkManager 只负责到点调用。
 *
 * 「当晚」是晚间窗口 [当天 18:00, 次日 06:00)，不是日历日上任意一次开始。
 * 过期任务只在计划当地日期、且不晚于计划时刻加 [GRACE_MINUTES] 时发送。
 */
object ReminderGate {
    const val NIGHT_START_HOUR = 18
    const val NIGHT_END_HOUR = 6

    /** WorkManager 不精确。超过这段仍不发，也不改用执行当天的日期补发。 */
    const val GRACE_MINUTES = 90L

    /** 允许比计划时刻早两分钟，吸收调度抖动。 */
    const val EARLY_SKEW_MS = 2 * 60_000L

    fun sendBed(enabled: Boolean, alreadyStartedTonight: Boolean): Boolean =
        enabled && !alreadyStartedTonight

    fun sendStrip(enabled: Boolean, inSuggestWindow: Boolean, alreadyRecorded: Boolean): Boolean =
        enabled && inSuggestWindow && !alreadyRecorded

    /**
     * 本晚窗口内是否已有睡眠会话开始。
     * [nightOf] 是当晚 18:00 所在的日期。例如 12 日 21:30 的提醒，窗口是 12 日 18:00 至 13 日 06:00。
     * 12 日 00:30 开始、早上已结束的那次属于上一晚，不抑制 12 日晚上的提醒。
     */
    fun startedThisNight(
        kind: SessionKind,
        status: SessionStatus,
        startUtcMs: Long,
        zone: ZoneId,
        nightOf: LocalDate,
    ): Boolean {
        if (kind != SessionKind.SLEEP || status == SessionStatus.DISCARDED) return false
        val start = Instant.ofEpochMilli(startUtcMs).atZone(zone)
        val windowStart = nightOf.atTime(NIGHT_START_HOUR, 0).atZone(zone)
        val windowEnd = nightOf.plusDays(1).atTime(NIGHT_END_HOUR, 0).atZone(zone)
        return !start.isBefore(windowStart) && start.isBefore(windowEnd)
    }

    /** 与 [startedThisNight] 相同。[today] 取当晚 18:00 的日期，不能再按开始日的日历日期比较。 */
    fun startedToday(
        kind: SessionKind,
        status: SessionStatus,
        startUtcMs: Long,
        zone: ZoneId,
        today: LocalDate,
    ): Boolean = startedThisNight(kind, status, startUtcMs, zone, today)

    /**
     * 这次 WorkRequest 现在还能不能发。
     * 用排程时写入的计划时刻、有效截止和当地日期，不用执行时刻的“今天”。
     * 时区用排程时保存的 [zone]，避免人已经换了时区就把旧任务发到新的当地早晨。
     */
    fun stillDue(
        plannedUtcMs: Long,
        validUntilUtcMs: Long,
        plannedLocalDate: LocalDate,
        nowUtcMs: Long,
        zone: ZoneId,
    ): Boolean {
        if (validUntilUtcMs < plannedUtcMs) return false
        val now = Instant.ofEpochMilli(nowUtcMs).atZone(zone)
        if (now.toLocalDate() != plannedLocalDate) return false
        if (nowUtcMs + EARLY_SKEW_MS < plannedUtcMs) return false
        if (nowUtcMs > validUntilUtcMs) return false
        return true
    }

    fun shouldSendBed(
        enabled: Boolean,
        alreadyStartedTonight: Boolean,
        plannedUtcMs: Long,
        validUntilUtcMs: Long,
        plannedLocalDate: LocalDate,
        nowUtcMs: Long,
        zone: ZoneId,
    ): Boolean = stillDue(plannedUtcMs, validUntilUtcMs, plannedLocalDate, nowUtcMs, zone) &&
        sendBed(enabled, alreadyStartedTonight)

    fun shouldSendStrip(
        enabled: Boolean,
        inSuggestWindow: Boolean,
        alreadyRecorded: Boolean,
        plannedUtcMs: Long,
        validUntilUtcMs: Long,
        plannedLocalDate: LocalDate,
        nowUtcMs: Long,
        zone: ZoneId,
    ): Boolean = stillDue(plannedUtcMs, validUntilUtcMs, plannedLocalDate, nowUtcMs, zone) &&
        sendStrip(enabled, inSuggestWindow, alreadyRecorded)
}
