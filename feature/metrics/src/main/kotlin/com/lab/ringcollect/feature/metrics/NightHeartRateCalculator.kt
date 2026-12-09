package com.lab.ringcollect.feature.metrics

import com.lab.ringcollect.core.model.BoundDevice
import com.lab.ringcollect.core.model.Metric
import com.lab.ringcollect.core.model.Sample
import com.lab.ringcollect.core.model.repo.NightHeartRateSummary
import java.time.ZoneId

private const val NIGHT_HR_MIN_SAMPLES = 5
private const val NIGHT_HR_TOO_FEW = "夜间心率样本过少"
private const val NIGHT_HR_NONE = "夜间无心率样本"

fun computeNightHeartRate(
    hrSamples: List<Sample>,
    bedtimeSamples: List<Sample>,
    devices: List<BoundDevice>,
    days: Int,
    nowUtcMs: Long,
    zone: ZoneId,
): List<NightHeartRateSummary> {
    val deduped = dedupeSamples(hrSamples).filter { it.metric == Metric.HR && it.value != null }
    val bed = dedupeSamples(bedtimeSamples)
    val today = MetricsTime.localDate(nowUtcMs, zone)
    val minDate = today.minusDays(days.toLong())
    val out = ArrayList<NightHeartRateSummary>()
    for (device in devices) {
        var date = today
        while (!date.isBefore(minDate)) {
            val (start, end) = MetricsTime.nightIntervalUtc(date, bed.filter { it.deviceId == device.deviceId }, zone)
            val hrs = deduped.filter { it.deviceId == device.deviceId && it.tsUtcMs in start until end }.map { it.value!! }
            val medianBpm = hrs.takeIf { it.isNotEmpty() }?.let { median(it) }
            val valid = hrs.size >= NIGHT_HR_MIN_SAMPLES
            val reason = when {
                hrs.isEmpty() -> NIGHT_HR_NONE
                !valid -> NIGHT_HR_TOO_FEW
                else -> null
            }
            out += NightHeartRateSummary(
                deviceId = device.deviceId,
                ringType = device.ringType,
                localDate = date.toString(),
                medianBpm = medianBpm,
                sampleCount = hrs.size,
                valid = valid && medianBpm != null,
                missingReason = reason,
            )
            date = date.minusDays(1)
        }
    }
    return out.sortedWith(compareBy({ it.localDate }, { it.deviceId }))
}
