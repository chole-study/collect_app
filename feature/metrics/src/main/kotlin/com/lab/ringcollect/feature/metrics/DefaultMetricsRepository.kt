package com.lab.ringcollect.feature.metrics

import com.lab.ringcollect.core.model.BoundDevice
import com.lab.ringcollect.core.model.LabelType
import com.lab.ringcollect.core.model.Metric
import com.lab.ringcollect.core.model.repo.CyclePrediction
import com.lab.ringcollect.core.model.repo.DailySteps
import com.lab.ringcollect.core.model.repo.DeviceRepository
import com.lab.ringcollect.core.model.repo.LabelRepository
import com.lab.ringcollect.core.model.repo.MetricsRepository
import com.lab.ringcollect.core.model.repo.NightTemp
import com.lab.ringcollect.core.model.repo.SampleRepository
import java.time.ZoneId
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine

/**
 * [MetricsRepository] 默认实现；WP5 接入 Room 后由 Hilt 注入依赖。
 */
class DefaultMetricsRepository(
    private val samples: SampleRepository,
    private val labels: LabelRepository,
    private val devices: DeviceRepository,
    private val zone: ZoneId = ZoneId.systemDefault(),
) : MetricsRepository {

    private val labelFrom = Long.MIN_VALUE / 4
    private val labelTo = Long.MAX_VALUE / 4

    override fun nightlyTemperature(days: Int): Flow<List<NightTemp>> {
        val now = System.currentTimeMillis()
        val from = now - days * MetricsTime.DAY_MS - MetricsTime.DAY_MS
        return combine(
            samples.samples(Metric.SKIN_TEMP, from, now),
            samples.samples(Metric.BEDTIME, from, now),
            devices.devices,
        ) { temps, beds, statuses ->
            val deviceList = statuses.map { it.device }
            computeNightlyTemperature(temps, beds, deviceList, days, now, zone)
        }
    }

    override fun dailySteps(days: Int): Flow<List<DailySteps>> {
        val now = System.currentTimeMillis()
        val from = now - days * MetricsTime.DAY_MS - MetricsTime.DAY_MS
        return combine(
            samples.samples(Metric.STEPS, from, now),
            devices.devices,
        ) { steps, statuses ->
            computeDailySteps(steps, statuses.map { it.device }, days, now, zone)
        }
    }

    override fun cyclePrediction(): Flow<CyclePrediction?> =
        combine(
            labels.labels(LabelType.PERIOD, labelFrom, labelTo),
            labels.labels(LabelType.PERIOD_DAILY_CHECK, labelFrom, labelTo),
            nightlyTemperature(120),
        ) { periods, checks, temps ->
            predictCycle(periods + checks, temps, System.currentTimeMillis(), zone)
        }
}

/** 将逐小时完整度接到 [SampleRepository] 的辅助类（WP5 可包装）。 */
class HourlyCoverageProvider(
    private val samples: SampleRepository,
    private val devices: DeviceRepository,
    private val zone: ZoneId = ZoneId.systemDefault(),
) {
    fun hourlyCoverage(fromUtcMs: Long, toUtcMs: Long): Flow<List<com.lab.ringcollect.core.model.repo.HourCoverage>> =
        combine(
            samples.samples(Metric.HR, fromUtcMs, toUtcMs),
            samples.samples(Metric.SKIN_TEMP, fromUtcMs, toUtcMs),
            devices.devices,
        ) { hrs, temps, statuses ->
            computeHourlyCoverage(
                hrs + temps,
                statuses.map { it.device },
                fromUtcMs,
                toUtcMs,
                zone,
            )
        }

    /** 在已有样本列表上计算（单元测试 / 离线脚本用）。 */
    fun computeFromSamples(
        allSamples: List<com.lab.ringcollect.core.model.Sample>,
        deviceList: List<BoundDevice>,
        fromUtcMs: Long,
        toUtcMs: Long,
    ) = computeHourlyCoverage(allSamples, deviceList, fromUtcMs, toUtcMs, zone)
}
