package com.lab.ringcollect.feature.cycle

import com.lab.ringcollect.testing.replay.assertEquals
import org.junit.jupiter.api.Test

class LhWindowTest {
    @Test
    fun averageOfCompletedCycles_setsTheStartDay() {
        assertEquals(11, LhWindow.startDay(listOf(28, 30, 32)))
        assertEquals(LhPrompt.NONE, LhWindow.prompt(cycleDay = 10, completedCycleLengths = listOf(28, 30, 32), recordedToday = false))
        assertEquals(LhPrompt.SUGGEST, LhWindow.prompt(cycleDay = 11, completedCycleLengths = listOf(28, 30, 32), recordedToday = false))
    }

    @Test
    fun noCompletedCycle_startsOnDay8() {
        assertEquals(8, LhWindow.startDay(emptyList()))
        assertEquals(LhPrompt.NONE, LhWindow.prompt(cycleDay = 7, completedCycleLengths = emptyList(), recordedToday = false))
        assertEquals(LhPrompt.SUGGEST, LhWindow.prompt(cycleDay = 8, completedCycleLengths = emptyList(), recordedToday = false))
        assertEquals(LhPrompt.NONE, LhWindow.prompt(cycleDay = null, completedCycleLengths = emptyList(), recordedToday = false))
    }

    @Test
    fun shortCycle_doesNotStartBeforeDay6() {
        assertEquals(6, LhWindow.startDay(listOf(20)))
        assertEquals(LhPrompt.NONE, LhWindow.prompt(cycleDay = 5, completedCycleLengths = listOf(20), recordedToday = false))
        assertEquals(LhPrompt.SUGGEST, LhWindow.prompt(cycleDay = 6, completedCycleLengths = listOf(20), recordedToday = false))
    }

    @Test
    fun recordedToday_replacesTheSuggestion() {
        assertEquals(LhPrompt.RECORDED, LhWindow.prompt(cycleDay = 12, completedCycleLengths = listOf(30), recordedToday = true))
        assertEquals(LhPrompt.NONE, LhWindow.prompt(cycleDay = 3, completedCycleLengths = listOf(30), recordedToday = true))
    }

    @Test
    fun snapshotUsesPeriodStarts_andTreatsNotTestedAsRecorded() {
        val snapshot = CycleSnapshot(
            periods = listOf(
                PeriodRecord(1, "2026-10-01", "2026-10-05", PeriodFlow.MEDIUM),
                PeriodRecord(2, "2026-10-29", "2026-11-02", PeriodFlow.MEDIUM),
            ),
            notTested = listOf(NotTestedRecord(9, "2026-11-08", "forgot")),
        )
        // 10-01 → 10-29 是 28 天，起测日 = 9。11-08 是周期第 11 天，且已记「没测」。
        assertEquals(LhPrompt.RECORDED, LhWindow.prompt(snapshot, "2026-11-08"))
        assertEquals(LhPrompt.SUGGEST, LhWindow.prompt(snapshot, "2026-11-07"))
        assertEquals(LhPrompt.NONE, LhWindow.prompt(snapshot, "2026-11-04"))
    }
}
