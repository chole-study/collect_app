package com.lab.ringcollect.feature.metrics

import com.lab.ringcollect.core.model.Metric
import com.lab.ringcollect.core.model.RingType
import com.lab.ringcollect.core.model.Sample
import com.lab.ringcollect.core.model.repo.SleepStageAvailability
import java.time.LocalDate
import java.time.ZoneId

private const val SLEEP_STAGE_ONLY_OURA =
    "睡眠分期仅 Oura 采集版上传正文可提供（SLEEP_STAGE）；本夜无样本"
private const val SLEEP_STAGE_NOT_IN_WINDOW = "就寝区间内无睡眠分期样本"

/**
 * 睡眠分期显式缺失（契约 D2 #4）。
 */
fun computeSleepStageAvailability(
    sleepStageSamples: List<Sample>,
    bedtimeSamples: List<Sample>,
    wakeLocalDate: LocalDate,
    ringType: RingType = RingType.OURA,
    zone: ZoneId,
): SleepStageAvailability {
    if (ringType != RingType.OURA) {
        return SleepStageAvailability(
            ringType = ringType,
            localDate = wakeLocalDate.toString(),
            available = false,
            sampleCount = 0,
            missingReason = "睡眠分期数据来源为 Oura（采集版上传正文），XALGO 无此指标",
        )
    }
    val bed = dedupeSamples(bedtimeSamples).filter { it.metric == Metric.BEDTIME }
    val (start, end) = MetricsTime.nightIntervalUtc(wakeLocalDate, bed, zone)
    val stages = dedupeSamples(sleepStageSamples).filter {
        it.metric == Metric.SLEEP_STAGE && it.tsUtcMs >= start && it.tsUtcMs < end
    }
    val available = stages.isNotEmpty()
    val reason = when {
        available -> null
        sleepStageSamples.none { it.metric == Metric.SLEEP_STAGE } -> SLEEP_STAGE_ONLY_OURA
        else -> SLEEP_STAGE_NOT_IN_WINDOW
    }
    return SleepStageAvailability(
        ringType = ringType,
        localDate = wakeLocalDate.toString(),
        available = available,
        sampleCount = stages.size,
        missingReason = reason,
    )
}
