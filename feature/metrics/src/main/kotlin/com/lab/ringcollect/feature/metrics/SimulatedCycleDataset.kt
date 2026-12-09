package com.lab.ringcollect.feature.metrics

import com.lab.ringcollect.core.model.BoundDevice
import com.lab.ringcollect.core.model.LabelType
import com.lab.ringcollect.core.model.Metric
import com.lab.ringcollect.core.model.RingType
import com.lab.ringcollect.core.model.Sample
import com.lab.ringcollect.core.model.repo.NightTemp
import com.lab.ringcollect.core.model.repo.UserLabel
import java.time.LocalDate
import java.time.ZoneId
import kotlin.math.roundToInt
import kotlin.random.Random

/**
 * 约 6 个月的模拟周期数据：周期 26–32 天随机、经期 4–6 天、排卵后体温升高 + 噪声、偶尔漏记。
 */
class SimulatedCycleDataset(
    val zone: ZoneId,
    val months: Int = 6,
    val seed: Int = 20261111,
) {
    val ouraDevice = BoundDevice(
        deviceId = 1L,
        ringType = RingType.OURA,
        mac = "AA:BB:CC:00:00:01",
        serial = "SIMOURA",
        model = "COR_08",
        firmware = "3.1.0",
        adNamePrefix = "Oura",
    )
    val nowUtcMs: Long = MetricsTime.localTimeUtcMs(
        LocalDate.of(2026, 11, 10),
        12,
        zone = zone,
    )
    val startDate: LocalDate = LocalDate.of(2026, 11, 10).minusMonths(months.toLong())
    val labels: List<UserLabel>
    val nightTemps: List<NightTemp>
    val trueNextPeriodStart: LocalDate

    init {
        val rnd = Random(seed)
        var id = 1L
        val labelOut = ArrayList<UserLabel>()
        var d = startDate
        val cycleStarts = ArrayList<LocalDate>()
        var nextCycle = 28
        while (d.isBefore(LocalDate.of(2026, 11, 10))) {
            cycleStarts += d
            val periodLen = rnd.nextInt(4, 7)
            for (i in 0 until periodLen) {
                val day = d.plusDays(i.toLong())
                if (rnd.nextInt(20) == 0) continue // 漏记
                val start = MetricsTime.localTimeUtcMs(day, 8, zone = zone)
                labelOut += UserLabel(
                    id = id++,
                    type = LabelType.PERIOD_DAILY_CHECK,
                    startUtcMs = start,
                    localDate = day.toString(),
                    valueJson = """{"is_period":true,"flow":"medium"}""",
                    createdUtcMs = start,
                    updatedUtcMs = start,
                )
            }
            nextCycle = rnd.nextInt(26, 33)
            d = d.plusDays(nextCycle.toLong())
        }
        trueNextPeriodStart = if (cycleStarts.size >= 2) {
            val lastLen = java.time.temporal.ChronoUnit.DAYS.between(
                cycleStarts[cycleStarts.size - 2],
                cycleStarts.last(),
            )
            cycleStarts.last().plusDays(lastLen)
        } else {
            cycleStarts.last().plusDays(28)
        }
        labels = labelOut
        nightTemps = buildNightTemps(cycleStarts, rnd)
    }

    private fun buildNightTemps(cycleStarts: List<LocalDate>, rnd: Random): List<NightTemp> {
        val out = ArrayList<NightTemp>()
        var d = startDate.plusDays(5)
        val end = LocalDate.of(2026, 11, 10)
        while (!d.isAfter(end)) {
            val cycleStart = cycleStarts.lastOrNull { !it.isAfter(d) } ?: cycleStarts.first()
            val dayInCycle = java.time.temporal.ChronoUnit.DAYS.between(cycleStart, d).toInt()
            val luteal = dayInCycle > 14
            val base = 36.4 + if (luteal) 0.3 else 0.0 + rnd.nextDouble(-0.08, 0.08)
            out += NightTemp(
                deviceId = ouraDevice.deviceId,
                ringType = RingType.OURA,
                localDate = d.toString(),
                medianC = (base * 100).roundToInt() / 100.0,
                sampleCount = 40,
                valid = true,
            )
            d = d.plusDays(1)
        }
        return out
    }

    fun skinTempSamples(): List<Sample> = nightTemps.flatMap { nt ->
        val date = LocalDate.parse(nt.localDate)
        val t = MetricsTime.localTimeUtcMs(date, 2, zone = zone)
        (0 until nt.sampleCount).map { i ->
            Sample(
                deviceId = ouraDevice.deviceId,
                metric = Metric.SKIN_TEMP,
                tsUtcMs = t + i * 600_000L,
                value = nt.medianC + (i % 3) * 0.01,
            )
        }
    }
}
