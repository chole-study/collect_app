package com.lab.ringcollect.feature.metrics

import com.lab.ringcollect.core.model.BoundDevice
import com.lab.ringcollect.core.model.Metric
import com.lab.ringcollect.core.model.RingType
import com.lab.ringcollect.core.model.Sample
import com.lab.ringcollect.core.model.SampleSource
import com.lab.ringcollect.core.model.repo.DailySteps
import com.lab.ringcollect.core.model.repo.DailyStepsDerivedComparison
import com.lab.ringcollect.core.model.repo.OuraStepCalibration
import java.time.ZoneId
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.booleanOrNull

/** DERIVED 步数在 [extra_json] 中的对照标记（D6：不写入当日主计数）。 */
const val STEPS_EXTRA_COMPARATIVE_ONLY = "comparative_only"

internal fun isCurrentStepSnapshot(extra: String?): Boolean = runCatching {
    val obj = Json.parseToJsonElement(extra ?: return false).jsonObject
    val cumulative = obj["cumulative"]?.jsonPrimitive ?: return false
    val source = obj["source"]?.jsonPrimitive ?: return false
    !cumulative.isString && cumulative.booleanOrNull == true && source.isString && source.content == "current_steps_snapshot"
}.getOrDefault(false)

/** 可解释的 Oura 步数估算参数（按 30 分钟窗分档步频）。 */
data class OuraStepModelConfig(
    val modelVersion: String = "oura-steps-v1",
    val sedentarySteps: Int = 30,
    val lightSteps: Int = 450,
    val moderateSteps: Int = 1200,
    val vigorousSteps: Int = 2400,
    val sedentaryMetMax: Double = 1.3,
    val lightMetMax: Double = 2.5,
    val moderateMetMax: Double = 4.0,
    val motionSedentaryMax: Double = 15.0,
    val acmMildBoost: Double = 1.15,
) {
    fun tierSteps(met: Double?, motion: Double?, acmMad: Double?): Int {
        val m = met ?: 1.0
        val enmo = motion ?: 0.0
        val base = when {
            m <= sedentaryMetMax && enmo <= motionSedentaryMax -> sedentarySteps
            m <= lightMetMax -> lightSteps
            m <= moderateMetMax -> moderateSteps
            else -> vigorousSteps
        }
        val boost = if ((acmMad ?: 0.0) > 8.0) acmMildBoost else 1.0
        return (base * boost).roundToInt()
    }
}

fun estimateOuraStepsForWindow(
    motionMetAcm: List<Sample>,
    bucketStartUtcMs: Long,
    bucketEndUtcMs: Long,
    config: OuraStepModelConfig,
    scale: Double = 1.0,
): Int {
    val inWindow = motionMetAcm.filter { it.tsUtcMs >= bucketStartUtcMs && it.tsUtcMs < bucketEndUtcMs }
    val met = inWindow.filter { it.metric == Metric.MET }.mapNotNull { it.value }.average().takeIf { !it.isNaN() }
    val motion = inWindow.filter { it.metric == Metric.MOTION }.mapNotNull { it.value }.average().takeIf { !it.isNaN() }
    val acm = inWindow.filter { it.metric == Metric.ACM_MAD }.mapNotNull { it.value }.average().takeIf { !it.isNaN() }
    if (met == null && motion == null && acm == null) return 0
    return (config.tierSteps(met, motion, acm) * scale).roundToInt()
}

/**
 * 为 Oura 设备生成 `source=DERIVED` 的 [Metric.STEPS] 样本（30 分钟窗，含 0 增量）。
 * 仅作对照，[extra_json] 标记 [STEPS_EXTRA_COMPARATIVE_ONLY]；与官方 stepcount 并存时不覆盖。
 */
fun estimateOuraStepSamples(
    activitySamples: List<Sample>,
    existingStepSamples: List<Sample>,
    ouraDeviceId: Long,
    fromUtcMs: Long,
    toUtcMs: Long,
    zone: ZoneId,
    config: OuraStepModelConfig = OuraStepModelConfig(),
    calibration: OuraStepCalibration? = null,
    derivedSeqStart: Int = 10_000,
): List<Sample> {
    val scale = calibration?.scaleFactor ?: 1.0
    val deduped = dedupeSamples(activitySamples)
    val ringStepsAt = dedupeSamples(existingStepSamples)
        .filter { it.deviceId == ouraDeviceId && it.metric == Metric.STEPS && it.source == SampleSource.RING }
        .groupBy { MetricsTime.align30MinBucketStart(it.tsUtcMs, zone) }
        .mapValues { (_, rows) -> rows.maxOf { it.seq } }
    val extraBase = buildJsonObject {
        put("model_version", config.modelVersion)
        put(STEPS_EXTRA_COMPARATIVE_ONLY, true)
        put("sedentary_steps", config.sedentarySteps)
        put("light_steps", config.lightSteps)
        put("moderate_steps", config.moderateSteps)
        put("vigorous_steps", config.vigorousSteps)
        calibration?.let {
            put("calibration_scale", it.scaleFactor)
            it.mapePercent?.let { mape -> put("calibration_mape_pct", mape) }
            put("calibration_windows", it.overlappingWindows)
        }
    }.toString()
    val out = ArrayList<Sample>()
    var t = MetricsTime.align30MinBucketStart(fromUtcMs, zone)
    var seq = derivedSeqStart
    while (t < toUtcMs) {
        if (t in ringStepsAt) {
            t += MetricsTime.STEP_BUCKET_MS
            continue
        }
        val steps = estimateOuraStepsForWindow(deduped, t, t + MetricsTime.STEP_BUCKET_MS, config, scale)
        out += Sample(
            deviceId = ouraDeviceId,
            metric = Metric.STEPS,
            tsUtcMs = t,
            seq = seq++,
            value = steps.toDouble(),
            source = SampleSource.DERIVED,
            extraJson = extraBase,
        )
        t += MetricsTime.STEP_BUCKET_MS
    }
    return out
}

/** 用重叠时段 XALGO 原生步数为每位被试标定比例因子，并输出 MAPE。 */
fun calibrateOuraStepModel(
    ouraActivity: List<Sample>,
    xalgoSteps: List<Sample>,
    ouraDeviceId: Long,
    xalgoDeviceId: Long,
    fromUtcMs: Long,
    toUtcMs: Long,
    zone: ZoneId,
    config: OuraStepModelConfig = OuraStepModelConfig(),
): OuraStepCalibration {
    val dedupedOura = dedupeSamples(ouraActivity)
    val dedupedXalgo = dedupeSamples(xalgoSteps).filter { it.deviceId == xalgoDeviceId && it.metric == Metric.STEPS && !isCurrentStepSnapshot(it.extraJson) }
    var t = MetricsTime.align30MinBucketStart(fromUtcMs, zone)
    val pairs = ArrayList<Pair<Double, Double>>()
    while (t < toUtcMs) {
        val end = t + MetricsTime.STEP_BUCKET_MS
        val predicted = estimateOuraStepsForWindow(
            dedupedOura.filter { it.deviceId == ouraDeviceId },
            t,
            end,
            config,
            1.0,
        ).toDouble()
        val actual = dedupedXalgo.filter { it.tsUtcMs >= t && it.tsUtcMs < end }.sumOf { it.value ?: 0.0 }
        if (actual > 0 && predicted > 0) pairs += predicted to actual
        t = end
    }
    if (pairs.isEmpty()) {
        return OuraStepCalibration(1.0, null, 0, config.modelVersion)
    }
    val scale = pairs.map { it.second / it.first }.average()
    val mape = pairs.map { (pred, act) -> abs(act - pred * scale) / act }.average() * 100.0
    return OuraStepCalibration(scale, mape, pairs.size, config.modelVersion)
}

/**
 * 运动页「今日步数」：仅统计 `source=RING`（含 Oura 官方 stepcount、XALGO 原生），不与 DERIVED 混合（D6）。
 */
fun computeDailySteps(
    stepSamples: List<Sample>,
    devices: List<BoundDevice>,
    days: Int,
    nowUtcMs: Long,
    zone: ZoneId,
): List<DailySteps> {
    val deduped = dedupeSamples(stepSamples).filter { it.metric == Metric.STEPS && it.value != null }
    val deviceById = devices.associateBy { it.deviceId }
    val today = MetricsTime.localDate(nowUtcMs, zone)
    val minDate = today.minusDays(days.toLong())

    val ringByDay = deduped.filter { it.source == SampleSource.RING }
        .groupBy { it.deviceId to MetricsTime.localDate(it.tsUtcMs, zone) }

    return ringByDay.mapNotNull { (key, rows) ->
        val (deviceId, date) = key
        if (date.isBefore(minDate)) return@mapNotNull null
        val device = deviceById[deviceId] ?: return@mapNotNull null
        val historical = rows.filterNot { isCurrentStepSnapshot(it.extraJson) }
        val snapshotOnly = historical.isEmpty()
        // A cumulative counter is not a delta. Prefer existing history if present;
        // otherwise expose only the latest snapshot for this device/local day.
        val sum = if (snapshotOnly) rows.maxWithOrNull(compareBy<Sample>({ it.tsUtcMs }, { it.seq }))!!.value!!.roundToInt()
            else historical.sumOf { it.value!! }.roundToInt()
        DailySteps(
            deviceId = deviceId,
            ringType = device.ringType,
            localDate = date.toString(),
            steps = sum,
            estimated = false,
            complete = !snapshotOnly,
            missingReason = if (snapshotOnly) "当前累计步数快照，非完整历史" else null,
        )
    }.sortedWith(compareBy({ it.localDate }, { it.deviceId }))
}

/** Oura DERIVED 估算步数对照（按日汇总，不与 [computeDailySteps] 混合）。 */
fun computeDailyStepsDerivedComparison(
    stepSamples: List<Sample>,
    devices: List<BoundDevice>,
    days: Int,
    nowUtcMs: Long,
    zone: ZoneId,
): List<DailyStepsDerivedComparison> {
    val ouraIds = devices.filter { it.ringType == RingType.OURA }.map { it.deviceId }.toSet()
    val deduped = dedupeSamples(stepSamples).filter {
        it.metric == Metric.STEPS && it.source == SampleSource.DERIVED && it.deviceId in ouraIds && it.value != null
    }
    val today = MetricsTime.localDate(nowUtcMs, zone)
    val minDate = today.minusDays(days.toLong())
    val deviceById = devices.associateBy { it.deviceId }
    return deduped
        .groupBy { it.deviceId to MetricsTime.localDate(it.tsUtcMs, zone) }
        .mapNotNull { (key, rows) ->
            val (deviceId, date) = key
            if (date.isBefore(minDate)) return@mapNotNull null
            val device = deviceById[deviceId] ?: return@mapNotNull null
            DailyStepsDerivedComparison(
                deviceId = deviceId,
                ringType = device.ringType,
                localDate = date.toString(),
                derivedSteps = rows.sumOf { it.value!! }.roundToInt(),
            )
        }
        .sortedWith(compareBy({ it.localDate }, { it.deviceId }))
}
