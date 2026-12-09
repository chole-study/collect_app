package com.lab.ringcollect.feature.metrics

import com.lab.ringcollect.core.model.*
import java.time.Instant
import java.time.ZoneId
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class CurrentCounterSemanticsTest {
    private val zone = ZoneId.of("Asia/Shanghai")
    private val t = Instant.parse("2026-11-18T15:59:00Z").toEpochMilli()
    private val marker = """{"cumulative":true,"source":"current_steps_snapshot","distance_raw":10,"calorie_raw":2}"""
    private val device = BoundDevice(1, RingType.XALGO, "SYNTHETIC", null, null, null, null)
    private fun step(ts: Long, value: Double, snapshot: Boolean = true, deviceId: Long = 1) =
        Sample(deviceId, Metric.STEPS, ts, value = value, source = SampleSource.RING, extraJson = if (snapshot) marker else null)

    @Test fun snapshotOnlyUsesLatestPerDeviceLocalDayAndIsIncomplete() {
        val rows = computeDailySteps(listOf(step(t, 100.0), step(t + 1000, 150.0), step(t + 120_000, 3.0)), listOf(device), 3, t + 180_000, zone)
        assertEquals(listOf(150, 3), rows.map { it.steps })
        assertTrue(rows.all { !it.complete && it.missingReason!!.contains("累计") })
    }
    @Test fun historicalDeltasAreNotAddedToCumulativeAndKeepOldCompleteness() {
        val rows = computeDailySteps(listOf(step(t, 100.0), step(t + 1000, 10.0, false), step(t + 2000, 20.0, false)), listOf(device), 3, t + 3000, zone)
        assertEquals(30, rows.single().steps)
        assertTrue(rows.single().complete)
        assertNull(rows.single().missingReason)
    }
    @Test fun onlyExactMarkerChangesSemantics() {
        assertTrue(isCurrentStepSnapshot(marker))
        for (bad in listOf(null, "bad", """{"cumulative":true}""", """{"cumulative":"true","source":"current_steps_snapshot"}""", """{"cumulative":true,"source":"other"}""")) {
            assertFalse(isCurrentStepSnapshot(bad))
        }
    }
    @Test fun cumulativeCountersCannotCalibrateThirtyMinuteActivity() {
        val activity = listOf(Sample(2, Metric.MET, t, value = 2.0))
        val calibration = calibrateOuraStepModel(activity, listOf(step(t, 5000.0)), 2, 1, t, t + 1800000, zone)
        assertEquals(0, calibration.overlappingWindows)
    }
}
