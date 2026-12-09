package com.lab.ringcollect.feature.metrics

import com.lab.ringcollect.core.model.LabelType
import com.lab.ringcollect.core.model.repo.CYCLE_PREDICTION_DISCLAIMER
import com.lab.ringcollect.core.model.repo.CyclePrediction
import com.lab.ringcollect.core.model.repo.CyclePredictionBasis
import com.lab.ringcollect.core.model.repo.MetricConfidence
import com.lab.ringcollect.core.model.repo.NightTemp
import com.lab.ringcollect.core.model.repo.UserLabel
import java.time.LocalDate
import java.time.ZoneId
import java.time.temporal.ChronoUnit
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.sqrt
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** 体温双相检测配置。 */
data class BbtDetectionConfig(
    val riseNights: Int = 3,
    val baselineNights: Int = 6,
    val riseThresholdC: Double = 0.2,
    val lutealDays: Int = 14,
)

data class CyclePredictionConfig(
    val maxCycles: Int = 6,
    val defaultCycleDays: Int = 28,
    val minIntervalDays: Int = 2,
    val minUncertaintyDays: Int = 2,
    val bbt: BbtDetectionConfig = BbtDetectionConfig(),
)

/**
 * 日历法 + 可选体温法经期预测（仅供参考）。
 */
fun predictCycle(
    labels: List<UserLabel>,
    nightlyTemps: List<NightTemp>,
    nowUtcMs: Long,
    zone: ZoneId,
    config: CyclePredictionConfig = CyclePredictionConfig(),
): CyclePrediction? {
    val periodStarts = extractPeriodStarts(labels, zone, config.minIntervalDays)
    if (periodStarts.isEmpty()) return null
    val lastStart = periodStarts.last()
    val today = MetricsTime.localDate(nowUtcMs, zone)

    val cycleLengths = if (periodStarts.size >= 2) {
        periodStarts.zipWithNext { a, b -> ChronoUnit.DAYS.between(a, b).toInt() }
    } else {
        emptyList()
    }
    val recent = cycleLengths.takeLast(config.maxCycles)
    val insufficient = recent.size < 2
    val avg = if (insufficient) {
        config.defaultCycleDays.toDouble()
    } else {
        weightedMean(recent)
    }
    val std = if (recent.size >= 2) stdDev(recent.map { it.toDouble() }) else config.minUncertaintyDays.toDouble()
    val uncertainty = max(config.minUncertaintyDays, std.roundToInt())

    var predictedStart = lastStart.plusDays(avg.roundToInt().toLong())
    var basis = CyclePredictionBasis.CALENDAR
    var ovulationDetected = false
    var ovulationWindowStart: LocalDate? = null
    var ovulationWindowEnd: LocalDate? = null

    val bbt = detectBbtShift(nightlyTemps, lastStart, today, config.bbt)
    if (bbt != null) {
        ovulationDetected = true
        basis = if (insufficient) CyclePredictionBasis.TEMPERATURE else CyclePredictionBasis.BOTH
        ovulationWindowStart = bbt.minusDays(1)
        ovulationWindowEnd = bbt.plusDays(1)
        predictedStart = bbt.plusDays(config.bbt.lutealDays.toLong())
    }

    val earliest = predictedStart.minusDays(uncertainty.toLong())
    val latest = predictedStart.plusDays(uncertainty.toLong())
    val fertileStart = ovulationWindowStart?.minusDays(5) ?: predictedStart.minusDays(19)
    val fertileEnd = ovulationWindowEnd ?: predictedStart.minusDays(13)

    val confidence = when {
        insufficient -> MetricConfidence.LOW
        recent.size >= 4 && ovulationDetected -> MetricConfidence.HIGH
        recent.size >= 3 -> MetricConfidence.MEDIUM
        else -> MetricConfidence.LOW
    }

    return CyclePrediction(
        nextPeriodStart = predictedStart.toString(),
        fertileWindowStart = fertileStart.toString(),
        fertileWindowEnd = fertileEnd.toString(),
        ovulationDetected = ovulationDetected,
        averageCycleDays = avg,
        basedOnCycles = recent.size,
        nextPeriodStartEarliest = earliest.toString(),
        nextPeriodStartLatest = latest.toString(),
        ovulationWindowStart = ovulationWindowStart?.toString(),
        ovulationWindowEnd = ovulationWindowEnd?.toString(),
        predictionBasis = basis,
        confidence = confidence,
        insufficientData = insufficient,
        disclaimerZh = CYCLE_PREDICTION_DISCLAIMER,
    )
}

fun extractPeriodStarts(
    labels: List<UserLabel>,
    zone: ZoneId,
    mergeGapDays: Int = 2,
): List<LocalDate> {
    val active = labels.filter { !it.deleted && it.type in setOf(LabelType.PERIOD, LabelType.PERIOD_DAILY_CHECK) }
    val days = mutableSetOf<LocalDate>()
    for (label in active) {
        when (label.type) {
            LabelType.PERIOD -> {
                val start = MetricsTime.localDate(label.startUtcMs, zone)
                val endDate = label.endUtcMs?.let { MetricsTime.localDate(it, zone) } ?: start
                var d = start
                while (!d.isAfter(endDate)) {
                    days += d
                    d = d.plusDays(1)
                }
            }
            LabelType.PERIOD_DAILY_CHECK -> {
                val json = runCatching { Json.parseToJsonElement(label.valueJson).jsonObject }.getOrNull()
                val isPeriod = json?.get("is_period")?.jsonPrimitive?.content == "true"
                val date = label.localDate?.let(LocalDate::parse)
                    ?: MetricsTime.localDate(label.startUtcMs, zone)
                if (isPeriod) days += date
            }
            else -> Unit
        }
    }
    if (days.isEmpty()) return emptyList()
    val sorted = days.sorted()
    val starts = ArrayList<LocalDate>()
    var blockStart = sorted.first()
    var prev = sorted.first()
    for (d in sorted.drop(1)) {
        if (ChronoUnit.DAYS.between(prev, d) > mergeGapDays) {
            starts += blockStart
            blockStart = d
        }
        prev = d
    }
    starts += blockStart
    return starts
}

private fun detectBbtShift(
    nightlyTemps: List<NightTemp>,
    currentCycleStart: LocalDate,
    today: LocalDate,
    config: BbtDetectionConfig,
): LocalDate? {
    val temps = nightlyTemps
        .filter { it.valid && !it.medianC.isNaN() }
        .filter {
            val d = LocalDate.parse(it.localDate)
            !d.isBefore(currentCycleStart) && !d.isAfter(today)
        }
        .sortedBy { it.localDate }
    if (temps.size < config.baselineNights + config.riseNights) return null
    for (i in config.baselineNights until temps.size) {
        val baseline = temps.subList(i - config.baselineNights, i).map { it.medianC }
        val rise = temps.subList(i, minOf(i + config.riseNights, temps.size)).map { it.medianC }
        if (rise.size < config.riseNights) break
        val baseMean = baseline.average()
        if (rise.all { it >= baseMean + config.riseThresholdC }) {
            return LocalDate.parse(temps[i].localDate)
        }
    }
    return null
}

private fun weightedMean(values: List<Int>): Double {
    val weights = (values.size downTo 1).map { it.toDouble() }
    val sumW = weights.sum()
    return values.mapIndexed { i, v -> v * weights[i] }.sum() / sumW
}

private fun stdDev(values: List<Double>): Double {
    if (values.size < 2) return 0.0
    val mean = values.average()
  val varSum = values.sumOf { (it - mean) * (it - mean) }
    return sqrt(varSum / (values.size - 1))
}
