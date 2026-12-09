package com.lab.ringcollect.util

import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter

private val SHORT = DateTimeFormatter.ofPattern("MM-dd HH:mm")
private val HM = DateTimeFormatter.ofPattern("HH:mm")
private val MD = DateTimeFormatter.ofPattern("M月d日")

fun formatLocalShort(utcMs: Long, zone: ZoneId = ZoneId.systemDefault()): String =
    Instant.ofEpochMilli(utcMs).atZone(zone).format(SHORT)

fun formatHm(utcMs: Long, zone: ZoneId = ZoneId.systemDefault()): String =
    Instant.ofEpochMilli(utcMs).atZone(zone).format(HM)

/** `M月d日`；与 [nowUtcMs] 同一天写"今天"，前一天写"昨天"。 */
fun formatDayLabel(utcMs: Long, nowUtcMs: Long, zone: ZoneId = ZoneId.systemDefault()): String {
    val day = Instant.ofEpochMilli(utcMs).atZone(zone).toLocalDate()
    val today = Instant.ofEpochMilli(nowUtcMs).atZone(zone).toLocalDate()
    return when (day) {
        today -> "今天"
        today.minusDays(1) -> "昨天"
        else -> day.format(MD)
    }
}

/** `7 小时 32 分` / `42 分`；不足 1 分钟写 `不到 1 分`。 */
fun formatDuration(ms: Long): String {
    val totalMin = (ms / 60_000L).coerceAtLeast(0)
    val h = totalMin / 60
    val m = totalMin % 60
    return when {
        h > 0 -> "$h 小时 $m 分"
        m > 0 -> "$m 分"
        else -> "不到 1 分"
    }
}

/** 运动计时器：`mm:ss`，超过 1 小时 `h:mm:ss`。 */
fun formatClock(ms: Long): String {
    val s = (ms / 1000L).coerceAtLeast(0)
    val h = s / 3600
    val m = (s % 3600) / 60
    val sec = s % 60
    return if (h > 0) "%d:%02d:%02d".format(h, m, sec) else "%02d:%02d".format(m, sec)
}

fun hoursSince(utcMs: Long?, nowUtcMs: Long = System.currentTimeMillis()): Double? =
    utcMs?.let { (nowUtcMs - it) / 3_600_000.0 }

/**
 * 补录时间的解析（只填 `HH:mm`，日期由规则推出）：
 * - 结束/起床时间 = **不晚于现在**的最近一个该时刻；
 * - 开始/就寝时间 = **早于对应结束时间**的最近一个该时刻（通常是前一天晚上）。
 * 纯函数，便于单测；解析失败返回 null。
 */
object BackfillTimes {
    fun parseHm(text: String): LocalTime? {
        val t = text.trim().replace('：', ':')
        val m = Regex("""^(\d{1,2}):?(\d{2})$""").matchEntire(t) ?: return null
        val h = m.groupValues[1].toInt()
        val min = m.groupValues[2].toInt()
        if (h !in 0..23 || min !in 0..59) return null
        return LocalTime.of(h, min)
    }

    /** 不晚于 [nowUtcMs] 的最近一个 [time]（今天或昨天）。 */
    fun latestAtOrBefore(time: LocalTime, nowUtcMs: Long, zone: ZoneId): Long {
        val now = Instant.ofEpochMilli(nowUtcMs).atZone(zone)
        var candidate = LocalDate.from(now).atTime(time).atZone(zone)
        if (candidate.isAfter(now)) candidate = candidate.minusDays(1)
        return candidate.toInstant().toEpochMilli()
    }

    /** 严格早于 [beforeUtcMs] 的最近一个 [time]。 */
    fun latestBefore(time: LocalTime, beforeUtcMs: Long, zone: ZoneId): Long {
        val ref = Instant.ofEpochMilli(beforeUtcMs).atZone(zone)
        var candidate = LocalDate.from(ref).atTime(time).atZone(zone)
        if (!candidate.isBefore(ref)) candidate = candidate.minusDays(1)
        return candidate.toInstant().toEpochMilli()
    }

    /** 整段补录（就寝→起床 / 运动开始→结束）。 */
    fun range(startText: String, endText: String, nowUtcMs: Long, zone: ZoneId): Pair<Long, Long>? {
        val start = parseHm(startText) ?: return null
        val end = parseHm(endText) ?: return null
        val endMs = latestAtOrBefore(end, nowUtcMs, zone)
        val startMs = latestBefore(start, endMs, zone)
        return startMs to endMs
    }

    /** "忘了点结束"时填的结束时间：必须晚于开始时间且不晚于现在，否则 null。 */
    fun endAfter(startUtcMs: Long, endText: String, nowUtcMs: Long, zone: ZoneId): Long? {
        val end = parseHm(endText) ?: return null
        val ms = latestAtOrBefore(end, nowUtcMs, zone)
        return ms.takeIf { it > startUtcMs }
    }
}
