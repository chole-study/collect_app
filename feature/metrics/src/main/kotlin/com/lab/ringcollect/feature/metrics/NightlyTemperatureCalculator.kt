package com.lab.ringcollect.feature.metrics

import com.lab.ringcollect.core.model.BoundDevice
import com.lab.ringcollect.core.model.Metric
import com.lab.ringcollect.core.model.Sample
import com.lab.ringcollect.core.model.repo.NightTemp
import java.time.LocalDate
import java.time.ZoneId

/** 夜间皮温中位数最少样本数（任务书 WP7）。 */
const val NIGHT_TEMP_MIN_SAMPLES = 30

const val NIGHT_TEMP_TOO_FEW = "夜间皮温样本少于 $NIGHT_TEMP_MIN_SAMPLES 个"
const val NIGHT_TEMP_NO_SAMPLES = "夜间无皮温样本"

/**
 * 每设备每晚 [Metric.SKIN_TEMP] 中位数；窗口默认本地 22:00–次日 09:00，可用 [Metric.BEDTIME] 覆盖。
 */
fun computeNightlyTemperature(
    skinTempSamples: List<Sample>,
    bedtimeSamples: List<Sample>,
    devices: List<BoundDevice>,
    days: Int,
    nowUtcMs: Long,
    zone: ZoneId,
): List<NightTemp> {
    val deduped = dedupeSamples(skinTempSamples)
    val bed = dedupeSamples(bedtimeSamples).filter { it.metric == Metric.BEDTIME }
    val deviceById = devices.associateBy { it.deviceId }
    val today = MetricsTime.localDate(nowUtcMs, zone)
    val minDate = today.minusDays(days.toLong())

  val rows = mutableListOf<NightTemp>()
    for (device in devices) {
        var date = today
        while (!date.isBefore(minDate)) {
            val (start, end) = MetricsTime.nightIntervalUtc(date, bed.filter { it.deviceId == device.deviceId }, zone)
            val temps = deduped.filter {
                it.deviceId == device.deviceId &&
                    it.metric == Metric.SKIN_TEMP &&
                    it.tsUtcMs >= start && it.tsUtcMs < end &&
                    it.value != null
            }.map { it.value!! }
            val median = if (temps.isNotEmpty()) median(temps) else null
            val valid = temps.size >= NIGHT_TEMP_MIN_SAMPLES
            val reason = when {
                temps.isEmpty() -> NIGHT_TEMP_NO_SAMPLES
                !valid -> NIGHT_TEMP_TOO_FEW
                else -> null
            }
            if (median != null || reason != null) {
                rows += NightTemp(
                    deviceId = device.deviceId,
                    ringType = device.ringType,
                    localDate = date.toString(),
                    medianC = median ?: Double.NaN,
                    sampleCount = temps.size,
                    valid = valid && median != null,
                    missingReason = reason,
                )
            }
            date = date.minusDays(1)
        }
    }
    return rows.sortedWith(compareBy<NightTemp> { it.localDate }.thenBy { it.deviceId })
}

fun median(values: List<Double>): Double {
    val s = values.sorted()
    return if (s.size % 2 == 1) {
        s[s.size / 2]
    } else {
        (s[s.size / 2 - 1] + s[s.size / 2]) / 2.0
    }
}

fun nightDatesBetween(minDate: LocalDate, maxDate: LocalDate): List<LocalDate> {
    val out = ArrayList<LocalDate>()
    var d = maxDate
    while (!d.isBefore(minDate)) {
        out += d
        d = d.minusDays(1)
    }
    return out
}
