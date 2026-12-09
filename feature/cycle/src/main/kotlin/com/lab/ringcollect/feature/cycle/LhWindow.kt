package com.lab.ringcollect.feature.cycle

import java.time.LocalDate
import java.time.temporal.ChronoUnit
import kotlin.math.roundToInt

/**
 * 试纸起测日（D13 Q6/Q7）。
 *
 * 起测日 = 已完成周期长度的平均值 − 19 天，不早于周期第 6 天。
 * 没有至少一个完整周期（两次来潮之间）时，从第 8 天起。
 * 这里只回答「今天要不要提示」，不返回日期、周期第几天或任何预测。
 */
enum class LhPrompt { NONE, SUGGEST, RECORDED }

object LhWindow {
    const val MIN_START_DAY = 6
    const val NO_HISTORY_START_DAY = 8
    const val LEAD_DAYS = 19

    fun startDay(completedCycleLengths: List<Int>): Int {
        if (completedCycleLengths.isEmpty()) return NO_HISTORY_START_DAY
        val mean = completedCycleLengths.average().roundToInt()
        return maxOf(MIN_START_DAY, mean - LEAD_DAYS)
    }

    fun prompt(cycleDay: Int?, completedCycleLengths: List<Int>, recordedToday: Boolean): LhPrompt {
        if (cycleDay == null || cycleDay < 1) return LhPrompt.NONE
        if (cycleDay < startDay(completedCycleLengths)) return LhPrompt.NONE
        return if (recordedToday) LhPrompt.RECORDED else LhPrompt.SUGGEST
    }

    fun prompt(snapshot: CycleSnapshot, today: String): LhPrompt {
        val todayDate = LocalDate.parse(today)
        val starts = snapshot.periods.map { LocalDate.parse(it.startLocalDate) }.distinct().sorted()
        val lengths = starts.zipWithNext { a, b -> ChronoUnit.DAYS.between(a, b).toInt() }.filter { it > 0 }
        val last = starts.lastOrNull { !it.isAfter(todayDate) }
        val cycleDay = last?.let { ChronoUnit.DAYS.between(it, todayDate).toInt() + 1 }
        val recorded = snapshot.lhTests.any { it.localDate == today } || snapshot.notTested.any { it.localDate == today }
        return prompt(cycleDay, lengths, recorded)
    }
}
