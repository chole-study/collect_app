package com.lab.ringcollect.feature.metrics

import com.lab.ringcollect.core.model.BoundDevice
import com.lab.ringcollect.core.model.LabelType
import com.lab.ringcollect.core.model.Metric
import com.lab.ringcollect.core.model.RingType
import com.lab.ringcollect.core.model.Sample
import com.lab.ringcollect.core.model.SampleSource
import com.lab.ringcollect.core.model.repo.UserLabel
import java.time.LocalDate
import java.time.ZoneId
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class MetricsCalculatorsTest {
    private val zone = ZoneId.of("Asia/Shanghai")
    private val oura = BoundDevice(1L, RingType.OURA, "AA:BB:CC:00:00:01", "O1", "COR", "1", "Oura")
    private val xalgo = BoundDevice(2L, RingType.XALGO, "C0:2E:84:32:05:65", "X1", "XALGO_RING", "1", "XALGO")

    @Test
    fun hourlyCoverage_emptyAndSingleRing() {
        val from = MetricsTime.localTimeUtcMs(LocalDate.of(2026, 11, 10), 0, zone = zone)
        val to = from + 3 * MetricsTime.HOUR_MS
        val empty = computeHourlyCoverage(emptyList(), listOf(oura), from, to, zone)
        assertEquals(3, empty.size)
        assertTrue(empty.all { !it.hasData && it.missingReason != null })

        val hr = Sample(oura.deviceId, Metric.HR, from + MetricsTime.HOUR_MS, value = 60.0)
        val filled = computeHourlyCoverage(listOf(hr), listOf(oura), from, to, zone)
        assertTrue(filled[1].hasData)
        assertFalse(filled[0].hasData)
    }

    @Test
    fun hourlyCoverage_respectsTimezone() {
        val ny = ZoneId.of("America/New_York")
        val from = MetricsTime.localTimeUtcMs(LocalDate.of(2026, 11, 10), 0, zone = ny)
        val hr = Sample(oura.deviceId, Metric.HR, from + 30 * 60_000L, value = 55.0)
        val cov = computeHourlyCoverage(listOf(hr), listOf(oura), from, from + MetricsTime.HOUR_MS, ny)
        assertEquals(1, cov.count { it.hasData })
    }

    @Test
    fun nightlyTemp_invalidWhenFewerThan30Samples() {
        val wake = LocalDate.of(2026, 11, 10)
        val nightStart = MetricsTime.localTimeUtcMs(wake.minusDays(1), 22, zone = zone)
        val samples = (0 until 10).map { i ->
            Sample(oura.deviceId, Metric.SKIN_TEMP, nightStart + i * 600_000L, value = 34.5)
        }
        val now = MetricsTime.localTimeUtcMs(wake, 10, zone = zone)
        val result = computeNightlyTemperature(samples, emptyList(), listOf(oura), 0, now, zone)
        assertEquals(1, result.size)
        assertFalse(result[0].valid)
        assertEquals(NIGHT_TEMP_TOO_FEW, result[0].missingReason)
    }

    @Test
    fun nightlyTemp_usesBedtimeWindow() {
        val wake = LocalDate.of(2026, 11, 10)
        val bedStart = MetricsTime.localTimeUtcMs(wake.minusDays(1), 0, 30, zone = zone)
        val bedEnd = MetricsTime.localTimeUtcMs(wake, 7, 0, zone = zone)
        val bed = Sample(oura.deviceId, Metric.BEDTIME, bedStart, endUtcMs = bedEnd)
        val samples = (0 until 35).map { i ->
            Sample(oura.deviceId, Metric.SKIN_TEMP, bedStart + i * 600_000L, value = 35.0)
        }
        val now = MetricsTime.localTimeUtcMs(wake, 10, zone = zone)
        val result = computeNightlyTemperature(samples, listOf(bed), listOf(oura), 1, now, zone)
        assertTrue(result[0].valid)
        assertEquals(35.0, result[0].medianC, 0.01)
    }

    @Test
    fun ouraSteps_calibrationAndDuplicates() {
        val day = LocalDate.of(2026, 11, 9)
        val t0 = MetricsTime.localTimeUtcMs(day, 10, zone = zone)
        val ouraActivity = listOf(
            Sample(oura.deviceId, Metric.MET, t0, value = 3.0),
            Sample(oura.deviceId, Metric.MOTION, t0, value = 40.0),
            Sample(oura.deviceId, Metric.MET, t0, value = 3.0, seq = 1),
        )
        val xalgoSteps = listOf(
            Sample(xalgo.deviceId, Metric.STEPS, t0, value = 1000.0),
        )
        val cal = calibrateOuraStepModel(
            ouraActivity, xalgoSteps, oura.deviceId, xalgo.deviceId,
            t0, t0 + MetricsTime.STEP_BUCKET_MS, zone,
        )
        assertTrue(cal.overlappingWindows >= 0)
        val derived = estimateOuraStepSamples(
            ouraActivity, emptyList(), oura.deviceId, t0, t0 + MetricsTime.STEP_BUCKET_MS, zone, calibration = cal,
        )
        assertEquals(1, derived.size)
        assertEquals(Metric.STEPS, derived[0].metric)
        assertTrue(derived[0].extraJson!!.contains(STEPS_EXTRA_COMPARATIVE_ONLY))
    }

    @Test
    fun dailySteps_ringOnly_excludesDerivedFromTotal() {
        val day = LocalDate.of(2026, 11, 10)
        val t0 = MetricsTime.localTimeUtcMs(day, 10, 0, ZoneId.of("UTC"))
        val now = MetricsTime.localTimeUtcMs(day, 20, 0, ZoneId.of("UTC"))
        val samples = listOf(
            Sample(oura.deviceId, Metric.STEPS, t0, value = 1200.0, source = SampleSource.RING),
            Sample(oura.deviceId, Metric.STEPS, t0, value = 800.0, source = SampleSource.DERIVED, seq = 10000),
        )
        val daily = computeDailySteps(samples, listOf(oura), 0, now, ZoneId.of("UTC"))
        assertEquals(1, daily.size)
        assertEquals(1200, daily[0].steps)
        assertFalse(daily[0].estimated)
        val cmp = computeDailyStepsDerivedComparison(samples, listOf(oura), 0, now, ZoneId.of("UTC"))
        assertEquals(800, cmp.single().derivedSteps)
    }

    @Test
    fun estimateOuraSteps_skipsBucketsWithOfficialStepcount() {
        val day = LocalDate.of(2026, 11, 10)
        val zoneUtc = ZoneId.of("UTC")
        val t0 = MetricsTime.localTimeUtcMs(day, 10, 0, zoneUtc)
        val official = Sample(oura.deviceId, Metric.STEPS, t0, value = 500.0, source = SampleSource.RING)
        val activity = listOf(Sample(oura.deviceId, Metric.MET, t0, value = 3.5))
        val derived = estimateOuraStepSamples(
            activity, listOf(official), oura.deviceId, t0, t0 + MetricsTime.STEP_BUCKET_MS, zoneUtc,
        )
        assertTrue(derived.isEmpty())
    }

    @Test
    fun nightAttribution_nonPlus0800Timezone() {
        val honolulu = ZoneId.of("Pacific/Honolulu")
        val shanghai = ZoneId.of("Asia/Shanghai")
        val utcMs = MetricsTime.localTimeUtcMs(LocalDate.of(2026, 11, 10), 1, 0, honolulu)
        assertEquals(LocalDate.of(2026, 11, 10), MetricsTime.nightLocalDate(utcMs, honolulu))
        assertNull(MetricsTime.nightLocalDate(utcMs, shanghai))
    }

    @Test
    fun hourlyCoverage_dstSpringForward_usEastern() {
        val ny = ZoneId.of("America/New_York")
        val dstDay = LocalDate.of(2026, 3, 8) // 美东夏令时开始日
        val hourBeforeGap = MetricsTime.localTimeUtcMs(dstDay, 1, 30, ny)
        val hourAfterGap = MetricsTime.localTimeUtcMs(dstDay, 3, 30, ny)
        val from = MetricsTime.floorToLocalHour(MetricsTime.localTimeUtcMs(dstDay, 0, 0, ny), ny)
        val to = from + 5 * MetricsTime.HOUR_MS
        val samples = listOf(
            Sample(oura.deviceId, Metric.HR, hourBeforeGap, value = 58.0),
            Sample(oura.deviceId, Metric.HR, hourAfterGap, value = 62.0),
        )
        val cov = computeHourlyCoverage(listOf(samples[0]), listOf(oura), from, to, ny)
        val withBoth = computeHourlyCoverage(samples, listOf(oura), from, to, ny)
        assertTrue(cov.any { it.hasData })
        assertEquals(2, withBoth.count { it.hasData })
        val (nightStart, nightEnd) = MetricsTime.nightIntervalUtc(LocalDate.of(2026, 3, 9), emptyList(), ny)
        assertTrue(nightEnd > nightStart)
        assertTrue(hourBeforeGap >= nightStart || hourAfterGap < nightEnd)
    }

    @Test
    fun sleepStage_missingReasonForOura() {
        val wake = LocalDate.of(2026, 11, 10)
        val status = computeSleepStageAvailability(emptyList(), emptyList(), wake, RingType.OURA, zone)
        assertFalse(status.available)
        assertNotNull(status.missingReason)
        val xalgoStatus = computeSleepStageAvailability(emptyList(), emptyList(), wake, RingType.XALGO, zone)
        assertTrue(xalgoStatus.missingReason!!.contains("XALGO"))
    }

    @Test
    fun cyclePrediction_insufficientDataUsesDefault28() {
        val start = MetricsTime.localTimeUtcMs(LocalDate.of(2026, 10, 1), 8, zone = zone)
        val labels = listOf(
            UserLabel(1, LabelType.PERIOD_DAILY_CHECK, start, localDate = "2026-10-01", valueJson = """{"is_period":true}""", createdUtcMs = start, updatedUtcMs = start),
            UserLabel(2, LabelType.PERIOD_DAILY_CHECK, start, localDate = "2026-10-02", valueJson = """{"is_period":true}""", createdUtcMs = start, updatedUtcMs = start),
        )
        val now = MetricsTime.localTimeUtcMs(LocalDate.of(2026, 10, 20), 12, zone = zone)
        val pred = predictCycle(labels, emptyList(), now, zone)
        assertNotNull(pred)
        assertTrue(pred!!.insufficientData)
        assertEquals(LocalDate.of(2026, 10, 29).toString(), pred.nextPeriodStart)
    }

    @Test
    fun simulatedCycle_medianCalendarErrorWithinThreeDays() {
        val sim = SimulatedCycleDataset(zone = zone)
        val pred = predictCycle(sim.labels, sim.nightTemps, sim.nowUtcMs, zone)
        assertNotNull(pred)
        val predicted = LocalDate.parse(pred!!.nextPeriodStart)
        val err = kotlin.math.abs(java.time.temporal.ChronoUnit.DAYS.between(predicted, sim.trueNextPeriodStart))
        assertTrue(err <= 3, "calendar error days=$err")
    }

    @Test
    fun dedupeSamples_keepsFirst() {
        val t = 1000L
        val a = Sample(1, Metric.HR, t, seq = 0, value = 1.0)
        val b = Sample(1, Metric.HR, t, seq = 0, value = 2.0)
        val d = dedupeSamples(listOf(a, b))
        assertEquals(1, d.size)
        assertEquals(1.0, d[0].value)
    }

    @Test
    fun nightHeartRate_singleDeviceNoData() {
        val wake = LocalDate.of(2026, 11, 10)
        val now = MetricsTime.localTimeUtcMs(wake, 12, zone = zone)
        val rows = computeNightHeartRate(emptyList(), emptyList(), listOf(xalgo), 0, now, zone)
        assertEquals(1, rows.size)
        assertFalse(rows[0].valid)
        assertNull(rows[0].medianBpm)
    }
}
