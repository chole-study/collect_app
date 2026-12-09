package com.lab.ringcollect.feature.metrics

import com.lab.ringcollect.core.model.Metric
import com.lab.ringcollect.core.model.Sample
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlin.math.floor

/** 时间工具：按「调用方 [ZoneId]」划分本地日/夜；存储仍为 UTC 毫秒（D6）。 */
object MetricsTime {
    const val HOUR_MS = 3_600_000L
    const val DAY_MS = 24 * HOUR_MS
    const val STEP_BUCKET_MS = 30 * 60_000L

    fun floorToLocalHour(utcMs: Long, zone: ZoneId): Long {
        val offsetMs = zone.rules.getOffset(Instant.ofEpochMilli(utcMs)).totalSeconds * 1000L
        return floor((utcMs + offsetMs).toDouble() / HOUR_MS).toLong() * HOUR_MS - offsetMs
    }

    fun localDate(utcMs: Long, zone: ZoneId): LocalDate =
        Instant.ofEpochMilli(utcMs).atZone(zone).toLocalDate()

    fun localTimeUtcMs(date: LocalDate, hour: Int, minute: Int = 0, zone: ZoneId): Long =
        date.atTime(hour, minute).atZone(zone).toInstant().toEpochMilli()

    /**
     * 夜晚归属日期：本地 22:00–次日 09:00 归为「起床日」。
     * 白天时段返回 null。
     */
    fun nightLocalDate(utcMs: Long, zone: ZoneId): LocalDate? {
        val zdt = Instant.ofEpochMilli(utcMs).atZone(zone)
        val h = zdt.hour
        return when {
            h >= 22 -> zdt.toLocalDate().plusDays(1)
            h < 9 -> zdt.toLocalDate()
            else -> null
        }
    }

    /**
     * 某「起床日」夜晚的 UTC 区间：默认本地 22:00（前一晚）至 09:00。
     * 若存在覆盖该夜的 [Metric.BEDTIME] 样本则优先用就寝区间。
     */
    fun nightIntervalUtc(
        wakeLocalDate: LocalDate,
        bedtimeSamples: List<Sample>,
        zone: ZoneId,
    ): Pair<Long, Long> {
        val defaultStart = localTimeUtcMs(wakeLocalDate.minusDays(1), 22, 0, zone)
        val defaultEnd = localTimeUtcMs(wakeLocalDate, 9, 0, zone)
        val overlapping = bedtimeSamples.filter { bed ->
            val end = bed.endUtcMs ?: return@filter false
            end > defaultStart && bed.tsUtcMs < defaultEnd
        }
        val best = overlapping.maxByOrNull { (it.endUtcMs ?: it.tsUtcMs) - it.tsUtcMs }
        return if (best != null && best.endUtcMs != null) {
            best.tsUtcMs to best.endUtcMs!!
        } else {
            defaultStart to defaultEnd
        }
    }

    fun align30MinBucketStart(utcMs: Long, zone: ZoneId): Long {
        val hour = floorToLocalHour(utcMs, zone)
        val offsetInHour = utcMs - hour
        val bucket = (offsetInHour / STEP_BUCKET_MS) * STEP_BUCKET_MS
        return hour + bucket
    }
}
