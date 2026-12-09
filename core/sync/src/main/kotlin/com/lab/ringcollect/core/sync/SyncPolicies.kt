package com.lab.ringcollect.core.sync

import com.lab.ringcollect.core.model.repo.SyncTrigger
import java.time.Instant
import java.time.LocalTime
import java.time.ZoneId

// 调度相关的纯函数：不碰 Android，方便单元测试。时区一律由调用方注入（D9 #1 "统一 ZoneId 注入"）。

/** 夜间窗口（跨午夜）：默认 22:00–09:00（本地时间）。 */
data class NightWindow(
    val start: LocalTime = LocalTime.of(22, 0),
    val end: LocalTime = LocalTime.of(9, 0),
) {
    fun contains(time: LocalTime): Boolean =
        if (start <= end) time >= start && time < end else time >= start || time < end
}

object NightWindowPolicy {
    /** 是否应该开着实时流：研究员开了夜间流开关，且本地时间在窗口内。 */
    fun shouldStream(enabled: Boolean, nowUtcMs: Long, zone: ZoneId, window: NightWindow = NightWindow()): Boolean =
        enabled && window.contains(Instant.ofEpochMilli(nowUtcMs).atZone(zone).toLocalTime())
}

object UnlockSyncPolicy {
    const val WAKE_HOUR_FROM = 5
    const val WAKE_HOUR_TO = 12
    const val MIN_RETRY_GAP_MS = 30 * 60_000L
    const val STALE_AFTER_MS = 2 * 3_600_000L

    /** 醒来同步失败后（戒指不在身边）再次解锁至少隔这么久才重试，避免每次解锁都发起一次蓝牙连接。 */
    const val WAKE_RETRY_GAP_MS = 5 * 60_000L

    /**
     * 手机解锁时要不要触发同步。
     * - 今天还没有成功做过醒来同步、本地时间在 05:00–12:00、且距上次尝试 ≥ 5 分钟 → [SyncTrigger.WAKE]（早上起床后补一次完整同步）。
     * - 否则距上次尝试 ≥ 30 分钟、距上次成功同步 ≥ 2 小时 → [SyncTrigger.SCHEDULED]（周期任务被系统推迟时的补偿）。
     * - 其余不触发（避免被试每次解锁都连一次蓝牙）。
     */
    fun decide(
        nowUtcMs: Long,
        zone: ZoneId,
        lastWakeLocalDate: String?,
        lastAttemptUtcMs: Long,
        lastCompleteUtcMs: Long?,
    ): SyncTrigger? {
        val local = Instant.ofEpochMilli(nowUtcMs).atZone(zone)
        val today = local.toLocalDate().toString()
        val sinceAttempt = nowUtcMs - lastAttemptUtcMs
        if (local.hour in WAKE_HOUR_FROM until WAKE_HOUR_TO && lastWakeLocalDate != today) {
            return if (sinceAttempt >= WAKE_RETRY_GAP_MS) SyncTrigger.WAKE else null
        }
        val sinceComplete = lastCompleteUtcMs?.let { nowUtcMs - it } ?: Long.MAX_VALUE
        return if (sinceAttempt >= MIN_RETRY_GAP_MS && sinceComplete >= STALE_AFTER_MS) SyncTrigger.SCHEDULED else null
    }
}

/** 一条"数据太久没更新"的提醒。[key] 用于节流（同一台设备同一类提醒不重复打扰）。 */
data class StaleReminder(val key: String, val title: String, val text: String)

object StaleDataPolicy {
    /** Oura：最新 BLE 事件超过 18 小时（契约 §4.1 `OURA_NOT_SYNCED`）。 */
    const val OURA_STALE_MS = 18 * 3_600_000L

    /** XALGO：距上次成功同步超过 8 小时（白天靠近手机即会自动同步；夜里不提醒）。 */
    const val XALGO_STALE_MS = 8 * 3_600_000L

    /** 同一类提醒至少间隔 4 小时。 */
    const val MIN_REMINDER_GAP_MS = 4 * 3_600_000L

    val QUIET_HOURS = NightWindow(start = LocalTime.of(22, 30), end = LocalTime.of(8, 0))

    fun ouraReminder(nowUtcMs: Long, latestBleEventUtcMs: Long?, hasOura: Boolean): StaleReminder? {
        if (!hasOura) return null
        val stale = latestBleEventUtcMs == null || nowUtcMs - latestBleEventUtcMs >= OURA_STALE_MS
        return if (stale) {
            StaleReminder("oura_stale", "配套采集需要同步", com.lab.ringcollect.core.model.SyncError.OURA_NOT_SYNCED.userMessage)
        } else {
            null
        }
    }

    fun xalgoReminder(nowUtcMs: Long, lastCompleteSyncUtcMs: Long?, hasXalgo: Boolean): StaleReminder? {
        if (!hasXalgo) return null
        val stale = lastCompleteSyncUtcMs == null || nowUtcMs - lastCompleteSyncUtcMs >= XALGO_STALE_MS
        return if (stale) {
            StaleReminder("xalgo_stale", "戒指需要同步", "戒指已经好几个小时没有同步了，请把手机放在戒指附近并打开蓝牙")
        } else {
            null
        }
    }

    /** 是否可以现在弹出：不在安静时段，且距同 key 上次提醒足够久。 */
    fun mayNotifyNow(nowUtcMs: Long, zone: ZoneId, lastReminderUtcMs: Long?): Boolean {
        val local = Instant.ofEpochMilli(nowUtcMs).atZone(zone).toLocalTime()
        if (QUIET_HOURS.contains(local)) return false
        return lastReminderUtcMs == null || nowUtcMs - lastReminderUtcMs >= MIN_REMINDER_GAP_MS
    }
}

/** 调度时哪些触发来源可以打断正在进行的夜间实时流。 */
object StreamPreemptPolicy {
    /** 定时任务不打断夜间流（一直连着，早上统一补历史）；用户主动、醒来、导出前同步可以打断。 */
    fun mayPreempt(trigger: SyncTrigger): Boolean = trigger != SyncTrigger.SCHEDULED && trigger != SyncTrigger.STREAM
}
