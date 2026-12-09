package com.lab.ringcollect.feature.metrics

import com.lab.ringcollect.core.model.BoundDevice
import com.lab.ringcollect.core.model.Metric
import com.lab.ringcollect.core.model.Sample
import com.lab.ringcollect.core.model.repo.HourCoverage
import java.time.ZoneId

private const val COVERAGE_MISSING = "本小时无 HR 或皮温样本"

/**
 * 过去 24 小时逐小时完整度：有 [Metric.HR] 或 [Metric.SKIN_TEMP] 即为有数据（契约 §6）。
 */
fun computeHourlyCoverage(
    samples: List<Sample>,
    devices: List<BoundDevice>,
    fromUtcMs: Long,
    toUtcMs: Long,
    zone: ZoneId,
): List<HourCoverage> {
    val deduped = dedupeSamples(samples)
    val present = deduped.asSequence()
        .filter {
            (it.metric == Metric.HR || it.metric == Metric.SKIN_TEMP) &&
                it.tsUtcMs >= fromUtcMs && it.tsUtcMs < toUtcMs
        }
        .map { it.deviceId to MetricsTime.floorToLocalHour(it.tsUtcMs, zone) }
        .toSet()
    val hourStart = MetricsTime.floorToLocalHour(fromUtcMs, zone)
    val deviceById = devices.associateBy { it.deviceId }
    return buildList {
        for (deviceId in deviceById.keys) {
            val ring = deviceById[deviceId]!!.ringType
            var h = hourStart
            while (h < toUtcMs) {
                val has = (deviceId to h) in present
                add(
                    HourCoverage(
                        deviceId = deviceId,
                        ringType = ring,
                        hourStartUtcMs = h,
                        hasData = has,
                        missingReason = if (has) null else COVERAGE_MISSING,
                    ),
                )
                h += MetricsTime.HOUR_MS
            }
        }
    }
}
